'use strict';

const stages = ['データ収集', '割安判定', '結果整理', '通知・保存'];
const glyphs = ['▤', '⌕', '▧', '♧'];
const colors = ['#38f49a', '#45c7ff', '#f1c760', '#c78cff'];
let wizardOffered = false;

function eventRows(day) {
  return snapshot.events.filter(e => day == null || e.day === day).map(e => {
    const color = rc[e.rank] || '#a6c5dc';
    return `<div class="event" style="--c:${color}"><span>${esc(e.time)}</span>
      <i class="point"></i><span class="type">${esc(labels[e.rank] || '通知')}</span>
      <span>${esc(e.title)}</span>${'<small class="monitor-text">'+esc(day == null ? (e.detail.split('\n').find(line=>line.includes(' · ') && line.includes('株 · ')) || '') : e.detail)+'</small>'}</div>`;
  }).slice(0, day == null ? 3 : undefined).join('') || '<p>表示できる通知履歴はありません。</p>';
}

function updateDashboard() {
  const k = snapshot.active;
  app.style.setProperty('--active', colors[k] || (snapshot.error ? '#ff727c' : '#8799ac'));
  app.classList.toggle('idle', k == null || k < 0);
  $('phase').textContent = snapshot.phase;
  $('detail').textContent = snapshot.status || '';
  $('overall').textContent = k >= 0 ? '処理中' : snapshot.error ? '要確認' : '待機中';
  $('bar').parentElement.hidden = true;
  $('flow').innerHTML = stages.map((name,i) => {
    const status = (snapshot.stages || [])[i] || '待機';
    return `<div class="step ${k===i?'live':status==='記録あり'?'done':''}" style="--c:${colors[i]}">
      <div class="orb">${glyphs[i]}</div><label>${name}</label><small>${esc(status)}</small></div>
      ${i<3?'<div class="connector '+(k===i?'done':'')+'"></div>':''}`;
  }).join('');
  $('markets').innerHTML = snapshot.markets.map((m,i) => {
    const match = /割安判定 (\d+) \/ (\d+)銘柄/.exec(m.summary);
    const known = match && +match[2] > 0;
    const ratio = known ? Math.min(100, +match[1] / +match[2] * 100) : 0;
    return `<div class="panel market"><div class="gauge ${known?'':'unknown'}" style="--p:${ratio}">
      <b>${known?ratio.toFixed(1)+'%':'—'}</b></div><div><h3>${i===0?'🇯🇵':'🇺🇸'} ${esc(m.name)}</h3>
      <strong>${known?Number(match[1]).toLocaleString()+' <small>/ '+Number(match[2]).toLocaleString()+' 銘柄</small>':'判定集計待ち'}</strong>
      <div class="state">${esc(m.date || '未確認')}</div></div></div>`;
  }).join('');
  $('tiers').innerHTML = labels.map((n,i) => `<button class="tier" data-rank="${i}" style="--edge:${['#42b86a','#e4b649','#e84e55'][i]};--dark:${['#0b4b28','#6b4210','#611016'][i]};--light:${['#b1ffd1','#ffe4a1','#ffbfc0'][i]}">
    <span class="rank">${n}</span><span class="leaf">❧</span><b>${snapshot.counts[i] == null ? '—' : snapshot.counts[i]}<small> 件</small></b><span class="leaf">❧</span></button>`).join('');
  $('events').innerHTML = eventRows(null);
  $('sysbanner').textContent = snapshot.error ? '! 取得状況を確認' : snapshot.phase;
  $('sysbanner').classList.toggle('warn', !!snapshot.error);
  $('sysinfo').textContent = snapshot.status || '';
  $('last').textContent = snapshot.latest || '最終更新 未確認';
  $('log').textContent = (snapshot.log || '').split('\n').slice(0,4).join('\n');
  document.querySelectorAll('#tiers .tier').forEach(button => button.onclick = () => {
    rankFilter=button.dataset.rank; marketFilter='all'; query=''; go('found');
  });
}

function showMenu() {
  const dialog=$('menu4');
  dialog.hidden=false;
  dialog.querySelector('button').focus();
}

function syncSign() {
  $('signkeep').textContent=sign?'スリープ防止 '+(prefs.keep?'ON':'OFF'):'';
  native('display',{sign,keep:sign&&prefs.keep});
}

const routeChange=go;
go=function(page){routeChange(page);syncSign()};
const toggleFromPrototype=signGo;
function showSign(){toggleFromPrototype();syncSign()}
$('mode').onclick=showSign;
$('navsign').onclick=showSign;
$('signkeep').onclick=()=>{prefs.keep=!prefs.keep;savePrefs();syncSign()};
$('menu').onclick=showMenu;
$('sysbanner').onclick=()=>go('report');
document.querySelector('.history .sectionhead button').onclick=()=>go('history');
document.addEventListener('click',e=>{
  const button=e.target.closest('button');
  if(!button)return;
  if(button.dataset.native)native(button.dataset.native);
  if(button.closest('#menu4')){
    $('menu4').hidden=true;
    if(button.dataset.go)go(button.dataset.go);
    if(button.hasAttribute('data-wizard'))startWizard();
  }
});
const prototypeDraw=drawPage;
drawPage=function(){
  prototypeDraw();
  if(route==='settings'){
    const control=document.createElement('button');
    control.textContent='初回設定ウィザードを再表示';
    control.onclick=startWizard;
    sub.querySelector('.page').append(control);
  }
};
function fitDevice(){
  app.classList.toggle('portrait',innerHeight>innerWidth);
  app.classList.toggle('compact',innerHeight<450);
  app.classList.toggle('wideportrait',innerHeight>innerWidth&&innerWidth>=500);
}
function applyMotion(){
  motion=prefs.motion;
  app.classList.toggle('no-motion',document.hidden||!motion||matchMedia('(prefers-reduced-motion: reduce)').matches);
}
function receive(data) {
  snapshot=data;
  const previous=stocks[selected];
  stocks=data.stocks;
  if(previous&&route==='detail'){
    selected=stocks.findIndex(s=>s.m===previous.m&&s.code===previous.code);
    if(selected<0)go(detailFrom);
  }
  Object.assign(prefs,data.prefs);
  document.querySelectorAll("[data-sec-status]").forEach(node=>node.textContent=secStatus());
  document.querySelectorAll("[data-stockdio-status]").forEach(node=>node.textContent=marketDataStatus('Stockdio',prefs.stockdioConfigured));
  document.querySelectorAll("[data-alpaca-status]").forEach(node=>node.textContent=marketDataStatus('Alpaca',prefs.alpacaConfigured));
  applyMotion();
  updateDashboard();
  if(route!=='home'&&(document.activeElement && document.activeElement.tagName)!=='INPUT'
      &&(document.activeElement && document.activeElement.tagName)!=='SELECT')drawPage();
  if(!wizardOffered&&data.firstRun){
    wizardOffered=true;
    startWizard();
  }
}
function focusRoute(value){
  if(value==='wizard')startWizard();
  else if(value==='signage'&&!sign)showSign();
  else if(value==='notifications')go('history');
  else if(value==='us')go('analysis');
  else if(value==='top')go('home');
}
function back(){
  if(!$('menu4').hidden){$('menu4').hidden=true;return true}
  if(!$('wizard4').hidden){close4();return true}
  if(route==='home'&&!sign)return false;
  go(route==='detail'?detailFrom:'home');
  return true;
}
window.addEventListener('resize',fitDevice);
document.addEventListener('visibilitychange',applyMotion);
fitDevice();
native('ready');
