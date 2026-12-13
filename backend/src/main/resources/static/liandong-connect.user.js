// ==UserScript==
// @name         PoolGuard 链动商家对账
// @namespace    https://tower.bluebirdapi.com/
// @version      1.1.0
// @description  登录商家后台后，授权同步指定账日的订单到青鸟塔台。
// @match        https://wzyp.cn/merchant/*
// @noframes
// @grant        none
// ==/UserScript==
(() => {
  'use strict';
  const tower = 'https://tower.bluebirdapi.com';
  if (!window.opener || window.top !== window.self) return;
  window.opener.postMessage({type:'pg-helper-loaded'},tower);
  const consentKey='poolguard-liandong-tab-consent';
  let active, approved=false, busy=false, pending;
  const button=document.createElement('button');
  button.type='button';
  button.style.cssText='position:fixed;bottom:24px;right:24px;z-index:2147483647;padding:14px 18px;background:#2459a9;color:white;border:0;border-radius:8px;cursor:pointer';
  const send=(type,data={})=>window.opener?.postMessage({type,nonce:active.nonce,...data},tower);
  const progress=text=>{button.textContent=text;};
  function allowedDay(day) {
    if (!/^\d{4}-\d{2}-\d{2}$/.test(day)) return false;
    const today=new Date(Date.now()+8*3600000).toISOString().slice(0,10);
    const end=active.rolling ? today : active.end;
    const offset=(Date.parse(end)-Date.parse(day))/86400000;
    return Number.isInteger(offset) && offset>=0 && offset<active.days;
  }
  window.addEventListener('message', async event => {
    const msg=event.data;
    if (event.origin!==tower || event.source!==window.opener || !msg) return;
    if (msg.type==='pg-range-init' && !active) {
      if (!/^[a-f0-9-]{36}$/.test(msg.nonce) || ![1,3,7,14,30].includes(msg.days) ||
          !/^\d{4}-\d{2}-\d{2}$/.test(msg.end)) return;
      active=msg;
      const scope=msg.rolling ? '每 15 分钟同步最近 '+msg.days+' 天' : '同步截至 '+msg.end+' 的 '+msg.days+' 天';
      progress('授权青鸟塔台'+scope+'的订单、退款和发货指纹');
      document.body.append(button);
      const grant=JSON.stringify([msg.nonce,msg.end,msg.days,msg.rolling]);
      const approve=()=>{
        sessionStorage.setItem(consentKey,grant);
        approved=true;button.disabled=true;progress('已授权，等待读取账单…');send('pg-approved');
      };
      button.onclick=approve;
      if (sessionStorage.getItem(consentKey)===grant) {approve();return;}
      send('pg-ready');
      return;
    }
    if (!active || msg.nonce!==active.nonce) return;
    if (msg.type==='pg-stop') {
      sessionStorage.removeItem(consentKey);
      approved=false;button.disabled=true;progress('同步已停止，请返回塔台。');return;
    }
    if (msg.type==='pg-range-init') {send(approved?'pg-approved':'pg-ready');return;}
    if (!approved) return;
    if (msg.type==='pg-saved' && pending?.day===msg.day) {
      pending=null;progress(msg.text);return;
    }
    if (msg.type!=='pg-read' || !allowedDay(msg.day) || busy) return;
    busy=true;
    try {
      if (pending?.day!==msg.day) pending=await collect(msg.day, text=>progress(msg.day+' '+text));
      if (approved) send('pg-statement',{statement:pending});
    } catch (e) {
      if (approved) {progress(e.message);send('pg-read-error',{day:msg.day,message:e.message});}
    } finally {busy=false;}
  });

  async function query(path, params) {
    let token = localStorage.getItem('auth-token') || '';
    try { const parsed = JSON.parse(token); token = typeof parsed === 'string' ? parsed : parsed?.value || parsed?.token || ''; } catch {}
    if (!token) throw new Error('请先登录链动商家后台');
    const response = await fetch(path,{method:'POST',credentials:'same-origin',mode:'same-origin',redirect:'error',
      headers:{'Content-Type':'application/json','Merchant-Token':token},body:JSON.stringify(params),signal:AbortSignal.timeout(20000)});
    let result;
    try { result=await response.json(); } catch { throw new Error('请在链动页面完成登录或验证'); }
    if (!response.ok || Number(result?.code)!==1 || !result.data) throw new Error('链动未返回订单，请确认商家已登录');
    return result.data;
  }

  function fen(value) {
    const s=String(value);
    if (!/^\d+(\.\d{1,2}0*)?$/.test(s)) throw new Error('订单金额格式异常');
    const [whole,fraction='']=s.split('.');
    return Number(whole)*100+Number(fraction.padEnd(2,'0').slice(0,2));
  }

  async function collect(day, progress) {
    const start=Date.parse(day+'T00:00:00+08:00')/1000;
    const orders=[], seen=new Set();
    let total;
    for (let page=1; page<=100; page++) {
      progress('正在读取第 '+page+' 页订单…');
      const data=await query('/merchantApi/order/list',{current:page,pageSize:20,status:999,trade_no:'',contact:'',
        card_no:'',start_time:start,end_time:start+86399});
      const n=Number(data.total);
      if (data.total==null || !Number.isInteger(n) || n<0 || n>2000 || (total!=null && total!==n) ||
          !Array.isArray(data.list) || data.list.length!==Math.min(20,n-orders.length)) throw new Error('分页结果不完整');
      total=n;
      for (const row of data.list) {
        const number=String(row.trade_no || '');
        if (!/^[a-zA-Z0-9_-]{1,100}$/.test(number) || seen.has(number)) throw new Error('订单编号缺失或重复');
        seen.add(number);
        const o={number,createdAt:Number(row.create_time),paidAt:Number(row.success_time||0),
          amountFen:fen(row.total_amount),status:Number(row.status),refundFen:null,fingerprints:[]};
        if (o.status===1) {
          const detail=await query('/merchantApi/Order/orderInfo',{trade_no:number});
          if (String(detail.trade_no)!==number) throw new Error('订单详情不匹配');
          if (detail.refund_amount!=null && detail.refund_amount!=='') o.refundFen=fen(detail.refund_amount);
          for (const card of detail.response?.cards || []) {
            if (typeof card==='string' && /^[a-f0-9]{32}$/.test(card.trim())) {
              const bytes=await crypto.subtle.digest('SHA-256',new TextEncoder().encode(card.trim()));
              o.fingerprints.push(Array.from(new Uint8Array(bytes),b=>b.toString(16).padStart(2,'0')).join(''));
            }
          }
        }
        orders.push(o);
      }
      if (orders.length===total) return {day,total,orders};
    }
    throw new Error('订单超过单账日读取上限');
  }
})();
