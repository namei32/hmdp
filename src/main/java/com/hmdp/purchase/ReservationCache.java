package com.hmdp.purchase;

import com.hmdp.seckill.SeckillOrderRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import java.util.*;

/** Reservations have no TTL. Expiry is a durable decision, never automatic key eviction. */
@Component
@RequiredArgsConstructor
public class ReservationCache {
    private final StringRedisTemplate redis;
    private final PurchaseProperties properties;
    private static final DefaultRedisScript<List> RESERVE=script("reserve",List.class);
    private static final DefaultRedisScript<Long> SEND=script("send",Long.class), APPLY=script("apply",Long.class);
    public record Admission(String status,PurchaseMessage message) {}
    public static String root(long voucher) { return "seckill:reservation:{"+voucher+"}:"; }
    public static String metadata(long voucher) { return root(voucher)+"metadata"; }
    public static String generation(long voucher,long epoch) { return root(voucher)+"g:"+epoch+":"; }
    public static String member(long user,String request) { return user+":"+request; }
    public static String hold(long voucher,long epoch,long user,String request) { return generation(voucher,epoch)+"hold:"+member(user,request); }
    private List<String> keys(long voucher,long epoch,long user,String request) {
        String g=generation(voucher,epoch);
        return List.of(metadata(voucher),g+"stock",g+"users",hold(voucher,epoch,user,request),g+"send",g+"resolve");
    }
    public boolean healthy(long voucher,long epoch) {
        var state=redis.opsForHash().entries(metadata(voucher));
        return Long.toString(epoch).equals(state.get("epoch")) && "READY".equals(state.get("state"))
                && serverRunId().equals(state.get("runId"))
                && redis.hasKey(generation(voucher,epoch)+"stock");
    }
    private String serverRunId() {
        String id=redis.execute((org.springframework.data.redis.core.RedisCallback<String>) connection->{
            var info=connection.serverCommands().info("server");
            return info==null?null:info.getProperty("run_id");
        });
        if(id==null || id.isBlank()) throw new IllegalStateException("Redis server identity unavailable");
        return id;
    }
    public void pause(long voucher) { redis.opsForHash().put(metadata(voucher),"state","PAUSED"); }
    public Admission reserve(long voucher,long epoch,long user,String request) {
        var result=redis.execute(RESERVE,keys(voucher,epoch,user,request),Long.toString(epoch),Long.toString(user),request,
                member(user,request),Long.toString(properties.getMaxQueueSeconds()*1000L));
        if (result==null || result.size()!=2) throw new IllegalStateException("Missing reservation result");
        String status=result.get(0).toString();
        PurchaseMessage message=(status.equals("RESERVED")||status.equals("EXISTING"))
                ?new PurchaseMessage(2,request,user,voucher,Long.parseLong(result.get(1).toString()),epoch):null;
        return new Admission(status,message);
    }
    /** Called with the activity row locked, in a fresh fenced generation only. No live stock overwrite. */
    public void bootstrap(SeckillOrderRepository.Inventory inventory,long epoch,List<ReservationLedger.Holder> holders) {
        long voucher=inventory.voucherId();String g=generation(voucher,epoch);
        String runId=serverRunId();
        // Do not expose READY until every key in this generation has been populated.
        redis.opsForHash().putAll(metadata(voucher),Map.of("state","PAUSED","epoch",Long.toString(epoch),
                "begin",Long.toString(inventory.beginMillis()),"end",Long.toString(inventory.endMillis()),"total",Integer.toString(inventory.stock()+holders.size()),"runId",runId));
        redis.opsForValue().set(g+"stock",Integer.toString(inventory.stock()));
        for(var holder:holders) {
            redis.opsForHash().put(g+"users",Long.toString(holder.user()),holder.request());
            redis.opsForHash().putAll(hold(voucher,epoch,holder.user(),holder.request()),Map.of(
                    "epoch",Long.toString(epoch),"user",Long.toString(holder.user()),"request",holder.request(),
                    "admittedAt","0","status","CONFIRMED","sendStatus","SENT",
                    "orderId",Long.toString(holder.order()),"version",Long.toString(holder.version())));
        }
        if(!runId.equals(serverRunId())) throw new IllegalStateException("Redis restarted during reconstruction");
        redis.opsForHash().put(metadata(voucher),"state","READY");
    }
    public List<PurchaseMessage> due(long voucher,long epoch,String index,int limit) {
        Set<String> entries=redis.opsForZSet().rangeByScore(generation(voucher,epoch)+index,0,System.currentTimeMillis(),0,limit);
        if(entries==null) return List.of();
        var messages=new ArrayList<PurchaseMessage>();
        for(String entry:entries) {
            String[] pair=entry.split(":",2);long user=Long.parseLong(pair[0]);
            var record=redis.opsForHash().entries(hold(voucher,epoch,user,pair[1]));
            if(record.isEmpty()) throw new IllegalStateException("Indexed reservation is missing");
            messages.add(new PurchaseMessage(2,pair[1],user,voucher,Long.parseLong(record.get("admittedAt").toString()),epoch));
        }
        return messages;
    }
    public boolean claim(PurchaseMessage m,String token) { return send(m,token,"claim")==1; }
    public void sent(PurchaseMessage m,String token) { send(m,token,"ack"); }
    private long send(PurchaseMessage m,String token,String mode) {
        Long result=redis.execute(SEND,List.of(metadata(m.voucherId()),hold(m.voucherId(),m.epoch(),m.userId(),m.requestId()),
                        generation(m.voucherId(),m.epoch())+"send"),Long.toString(m.epoch()),member(m.userId(),m.requestId()),mode,token,
                Long.toString(properties.getReservationLeaseMillis()));
        if(result==null) throw new IllegalStateException("Unknown sender result");return result;
    }
    public long apply(long voucher,long epoch,long user,String request,boolean release,String order,long version) {
        Long result=redis.execute(APPLY,keys(voucher,epoch,user,request),Long.toString(epoch),Long.toString(user),request,
                member(user,request),release?"RELEASE":"CONFIRM",order,Long.toString(version));
        if(result==null) throw new IllegalStateException("Unknown reservation transition");return result;
    }
    public PurchaseMessage message(long voucher,long epoch,long user,String request) {
        Object time=redis.opsForHash().get(hold(voucher,epoch,user,request),"admittedAt");
        return time==null?null:new PurchaseMessage(2,request,user,voucher,Long.parseLong(time.toString()),epoch);
    }
    public boolean exists(long voucher,long epoch,long user,String request) { return redis.hasKey(hold(voucher,epoch,user,request)); }
    private static <T> DefaultRedisScript<T> script(String name,Class<T> type) {
        var script=new DefaultRedisScript<T>();script.setLocation(new ClassPathResource("lua/reservation/"+name+".lua"));script.setResultType(type);return script;
    }
}
