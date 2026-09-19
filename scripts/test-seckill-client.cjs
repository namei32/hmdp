const assert = require("node:assert/strict");
const fs = require("node:fs");
const vm = require("node:vm");
const crypto = require("node:crypto").webcrypto;

(async () => {
  let checks = 0;
  for (const directory of ["hmdp", "hmdp-classic"]) {
    const root = "nginx-1.18.0/html/" + directory;
    const html = fs.readFileSync(root + "/shop-detail.html", "utf8");
    const source = [...html.matchAll(/<script>([\s\S]*?)<\/script>/g)].at(-1)[1];
    let options;
    let stored = new Map();
    let calls = [];
    let messages = [];
    let timers = [];
    const orderId = "9007199254740993";
    const payload = Buffer.from(JSON.stringify({sub: "10"})).toString("base64url");
    const context = {
      Vue: function(config) { options = config; },
      util: {}, crypto, Uint8Array, Date,
      atob: s => Buffer.from(s, "base64").toString(),
      readAccessToken: () => "header." + payload + ".signature",
      sessionStorage: {
        getItem: key => stored.get(key) || null,
        setItem: (key, value) => stored.set(key, String(value)),
        removeItem: key => stored.delete(key)
      },
      setTimeout: fn => { timers.push(fn); return timers.length; },
      clearTimeout: () => {},
      axios: {
        post: async (...args) => { calls.push(["post", ...args]); return {data: orderId}; },
        get: async (...args) => { calls.push(["get", ...args]); return {data: {status: "SUCCEEDED", orderId}}; }
      }
    };
    vm.runInNewContext(source, context);
    const component = Object.assign({}, options.methods, {
      $message: Object.fromEntries(["success", "info", "warning", "error"].map(kind => [kind, message => messages.push([kind, message])]))
    });
    const voucher = {id: 20, stock: 10, beginTime: "2020-01-01", endTime: "2099-01-01"};
    const flush = async () => { for (let i = 0; i < 12; i++) await Promise.resolve(); };
    component.seckill(voucher);
    await flush();
    assert.equal(calls.filter(c => c[0] === "get").length, 0);
    assert.equal(stored.get("seckill-request:10:20:order"), orderId);
    assert(messages.some(m => m[0] === "success" && m[1].includes(orderId)));
    checks++;

    // Response loss: preserve request identity and recover the canonical order by voucher.
    stored.clear(); calls.length = 0; messages.length = 0;
    context.axios.post = async (...args) => { calls.push(["post", ...args]); throw new Error("connection lost"); };
    component.seckill(voucher);
    await flush();
    const originalKey = stored.get("seckill-request:10:20");
    assert(originalKey);
    assert(calls.some(c => c[0] === "get" && c[1] === "/seckill/requests/" + originalKey));
    assert.equal(stored.get("seckill-request:10:20:order"), orderId);
    checks++;

    // Unknown results keep the same key and never show success or clear the attempt.
    stored.delete("seckill-request:10:20:order"); calls.length = 0; messages.length = 0;
    context.axios.get = async () => ({data: {status: "UNKNOWN", description: "结果待确认"}});
    component.seckill(voucher);
    await flush();
    assert.equal(stored.get("seckill-request:10:20"), originalKey);
    assert(!messages.some(m => m[0] === "success"));
    assert.equal(calls.find(c => c[0] === "post")[3].headers["Idempotency-Key"], originalKey);
    checks++;

    // Accepted is not a created order; bounded polling never generates another POST.
    stored.clear(); calls.length = 0; messages.length = 0; timers = [];
    context.axios.post = async (...args) => { calls.push(["post", ...args]); return {data: {status: "ACCEPTED", description: "已受理"}}; };
    component.seckill(voucher);
    await flush();
    assert(!stored.get("seckill-request:10:20:order"));
    assert(!messages.some(m => m[0] === "success"));
    for (let i=0; i<20 && timers.length; i++) { const fn=timers.shift(); fn(); await flush(); }
    assert.equal(timers.length,0);
    assert.equal(calls.filter(c => c[0] === "post").length,1);
    checks++;

    // Rejection ends polling and an explicit new click starts a new attempt.
    const rejectedKey=stored.get("seckill-request:10:20");
    context.axios.get=async()=>({data:{status:"REJECTED",description:"库存不足"}});
    await component.pollPurchaseRequest(rejectedKey,"seckill-request:10:20",0);
    component.seckill(voucher); await flush();
    assert.notEqual(stored.get("seckill-request:10:20"),rejectedKey);
    assert(!messages.some(m => m[0] === "success"));
    checks++;

    stored.clear();calls.length=0;messages.length=0;
    stored.set("seckill-request:10:20",rejectedKey);
    stored.set("seckill-request:10:20:order",orderId);
    context.axios.get=async(path)=>({data:path.startsWith("/orders/")?{status:"CLOSED"}:{status:"UNKNOWN"}});
    context.axios.post=async(...args)=>{calls.push(["post",...args]);return {data:{status:"ACCEPTED"}};};
    await component.seckill({...voucher,stock:0});await flush();
    assert.notEqual(stored.get("seckill-request:10:20"),rejectedKey);
    assert.equal(calls.filter(c=>c[0]==="post").length,1);
    checks++;

    // A true network error has no response object; the shared interceptor must still reject normally.
    let rejectNetwork;
    const common = fs.readFileSync(root + "/js/common.js", "utf8");
    vm.runInNewContext(common, {
      axios: {defaults: {}, interceptors: {
        request: {use() {}},
        response: {use(success, failure) { rejectNetwork = failure; }}
      }},
      sessionStorage: context.sessionStorage, console: {log() {}}, Promise
    });
    await assert.rejects(rejectNetwork(new Error("offline")), error =>
      typeof error === "string" && error.includes("待确认"));
    checks++;
  }
  for (const root of ["hmdp", "hmdp-classic"]) checks += await checkLifecyclePages(root);
  console.log("Seckill browser logic checks:", checks);
})().catch(error => { console.error(error); process.exitCode = 1; });

async function checkLifecyclePages(directory) {
  const root="nginx-1.18.0/html/"+directory;
  function load(name,axios) {
    let options;
    const html=fs.readFileSync(root+"/"+name,"utf8");
    const source=[...html.matchAll(/<script>([\s\S]*?)<\/script>/g)].at(-1)[1];
    vm.runInNewContext(source,{Vue:function(o){options=o;},axios,util:{getUrlParam:()=>null},Date});
    return Object.assign({},options.data,options.methods,{$message:{success(){},error(){},info(){}}});
  }
  const id="9007199254740993";
  let current={orderId:id,title:"test",status:"UNPAID",managed:true,amount:500};
  let calls=[];
  const axios={
    get:async(path)=>({data:path==="/orders"?[current]:current}),
    post:async(path,body)=>{
      calls.push([path,body]);
      if(path.endsWith("/payment"))return {data:{paymentNo:"payment-1"}};
      current={...current,status:path.endsWith("/close")?"CLOSED":"PAID"};return {data:current};
    }
  };
  const orders=load("orders.html",axios);
  await orders.load(true);await orders.openOrder(id);
  assert.equal(orders.detail.orderId,id);
  await orders.pay();assert.equal(orders.detail.status,"PAID");
  assert(calls.some(c=>c[0]==="/payments/payment-1/simulate"));
  current={...current,status:"UNPAID"};await orders.openOrder(id);
  await orders.closeOrder();assert.equal(orders.detail.status,"CLOSED");
  current={...current,status:"UNPAID"};await orders.openOrder(id);
  axios.post=async(path)=>{
    if(path.endsWith("/payment"))return {data:{paymentNo:"payment-1"}};
    current={...current,status:"PAID"};throw new Error("response lost");
  };
  await orders.pay();assert.equal(orders.detail.status,"PAID");assert.equal(orders.busy,false);
  const merchant=load("merchant.html",{post:async(path,body)=>{calls.push([path,body]);return {data:path==="/voucher/seckill"?123:{orderId:id,status:"USED"}};}});
  merchant.shopId="1";await merchant.publish();
  assert.equal(merchant.publishedId,"123");
  assert.equal(calls.find(c=>c[0]==="/voucher/seckill")[1].payValue,500);
  merchant.code="test-code";await merchant.redeem();assert.equal(merchant.redeemed.status,"USED");
  return 5;
}
