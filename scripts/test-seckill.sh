#!/usr/bin/env bash
# Starts disposable local infrastructure; never connects to the application's normal ports.
set -euo pipefail
for binary in java mvn node python3 mysqld mysqladmin redis-server kafka-storage kafka-server-start; do
  command -v "$binary" >/dev/null || { echo "Missing dependency: $binary" >&2; exit 1; }
done
TASK_REPO_DIR="$(cd "$(dirname "$0")/.." && pwd)"
TASK_TEST_DIR="$(mktemp -d "${TMPDIR:-/tmp}/hmdp-seckill-it.XXXXXX")"
TASK_MYSQL_PID=""
TASK_REDIS_PID=""
TASK_KAFKA_PID=""
cleanup() {
  for TASK_PROCESS in "$TASK_KAFKA_PID" "$TASK_REDIS_PID" "$TASK_MYSQL_PID"; do
    if [ -n "$TASK_PROCESS" ]; then kill "$TASK_PROCESS" 2>/dev/null || true; fi
  done
  for TASK_PROCESS in "$TASK_KAFKA_PID" "$TASK_REDIS_PID" "$TASK_MYSQL_PID"; do
    if [ -n "$TASK_PROCESS" ]; then wait "$TASK_PROCESS" 2>/dev/null || true; fi
  done
  TASK_KAFKA_PID=""; TASK_REDIS_PID=""; TASK_MYSQL_PID=""
  echo "Disposable test logs/data retained at: $TASK_TEST_DIR"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
python3 - <<'PY'
import socket
for port in (13388,16388,19092,19093):
    with socket.socket() as probe:
        if probe.connect_ex(("127.0.0.1",port)) == 0:
            raise SystemExit(f"Port {port} is occupied; refusing to reuse or stop an existing service.")
PY
mkdir -p "$TASK_TEST_DIR/mysql" "$TASK_TEST_DIR/redis" "$TASK_TEST_DIR/kafka"
mysqld --no-defaults --initialize-insecure --datadir="$TASK_TEST_DIR/mysql" --log-error="$TASK_TEST_DIR/mysql-init.log"
mysqld --no-defaults --datadir="$TASK_TEST_DIR/mysql" --socket="$TASK_TEST_DIR/mysql.sock" \
  --port=13388 --bind-address=127.0.0.1 --mysqlx=OFF --log-error="$TASK_TEST_DIR/mysql.log" \
  --pid-file="$TASK_TEST_DIR/mysql.pid" &
TASK_MYSQL_PID=$!
redis-server --bind 127.0.0.1 --port 16388 --save "" --appendonly no \
  --dir "$TASK_TEST_DIR/redis" --logfile "$TASK_TEST_DIR/redis.log" &
TASK_REDIS_PID=$!
cat > "$TASK_TEST_DIR/kafka.properties" <<EOF
process.roles=broker,controller
node.id=1
controller.quorum.bootstrap.servers=127.0.0.1:19093
listeners=PLAINTEXT://127.0.0.1:19092,CONTROLLER://127.0.0.1:19093
advertised.listeners=PLAINTEXT://127.0.0.1:19092,CONTROLLER://127.0.0.1:19093
controller.listener.names=CONTROLLER
listener.security.protocol.map=CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT
inter.broker.listener.name=PLAINTEXT
log.dirs=$TASK_TEST_DIR/kafka
num.partitions=3
offsets.topic.replication.factor=1
transaction.state.log.replication.factor=1
transaction.state.log.min.isr=1
group.initial.rebalance.delay.ms=0
EOF
TASK_CLUSTER_ID="$(python3 -c 'import uuid,base64; print(base64.urlsafe_b64encode(uuid.uuid4().bytes).decode().rstrip("="))')"
kafka-storage format --standalone --cluster-id "$TASK_CLUSTER_ID" --config "$TASK_TEST_DIR/kafka.properties" \
  > "$TASK_TEST_DIR/kafka-format.log" 2>&1
kafka-server-start "$TASK_TEST_DIR/kafka.properties" > "$TASK_TEST_DIR/kafka-server.log" 2>&1 &
TASK_KAFKA_PID=$!
python3 - <<'PY'
import socket,time
deadline=time.monotonic()+40
remaining={13388,16388,19092}
while remaining and time.monotonic()<deadline:
    for port in list(remaining):
        with socket.socket() as probe:
            probe.settimeout(.2)
            if probe.connect_ex(("127.0.0.1",port)) == 0:
                remaining.remove(port)
    if remaining: time.sleep(.2)
if remaining: raise SystemExit(f"Test services did not start: {remaining}")
PY
cd "$TASK_REPO_DIR"
node scripts/test-seckill-client.cjs
mvn -q clean -Dseckill.it=true -Dseckill.kafka.it=true test "$@" > "$TASK_TEST_DIR/tests.log" 2>&1 || {
  tail -80 "$TASK_TEST_DIR/tests.log"; exit 1;
}
python3 - <<'PY'
from pathlib import Path
import xml.etree.ElementTree as E
reports=[E.parse(p).getroot() for p in Path("target/surefire-reports").glob("TEST-*.xml")]
print("Tests:",sum(int(r.get("tests",0)) for r in reports),
      "Failures:",sum(int(r.get("failures",0)) for r in reports),
      "Errors:",sum(int(r.get("errors",0)) for r in reports),
      "Skipped:",sum(int(r.get("skipped",0)) for r in reports))
PY

python3 scripts/collect-reservation-evidence.py
