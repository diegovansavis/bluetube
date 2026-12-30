package com.bluetube.app

/**
 * Bloqueio de anúncios do BlueTube em 3 camadas:
 *  1) Rede: shouldInterceptRequest barra domínios e caminhos de anúncio
 *     (doubleclick, pagead, ptracking etc.) antes de baixarem.
 *  2) HTML: o documento principal do YouTube é reescrito na hora com um
 *     <script> logo após <head> — os ganchos de fetch/XHR entram ANTES
 *     dos scripts do YouTube, então até a primeira resposta da API
 *     interna já chega limpa.
 *  3) API: o script apaga os campos de anúncio das respostas youtubei
 *     (adPlacements, playerAds, adSlots...) e varre o DOM dos containers
 *     de anúncio do feed, lateral e Shorts.
 * Não toca em vídeo, login, comentários nem botões do player.
 */
object AdBlock {

    private val AD_HOSTS = listOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "adservice.google.com", "adform.net", "adnxs.com", "ads.yahoo.com",
        "criteo.com", "criteo.net", "outbrain.com", "taboola.com",
        "adroll.com", "advertising.com", "scorecardresearch.com",
        "chartboost.com", "inmobi.com", "applovin.com", "moloco.com",
        "pubmatic.com", "rubiconproject.com", "openx.net", "smartadserver.com",
        "spotxchange.com", "spotx.tv", "teads.tv", "vidazoo.com",
        "betweenx.com", "springserve.com", "aniview.com", "ironsrc.com",
        "supersonicads.com", "digitalturbine.com", "tapjoy.com",
        "fyber.com", "inner-active.mobi", "startapp.com", "leadbolt.com",
        "appnext.com", "revmob.com", "kidoz.net", "adcolony.com",
        "vungle.com", "unity3d.com", "smaato.net", "bidease.com",
        "adtrue.com", "admixer.net", "admanmedia.com", "admedia.com",
        "advertiserurl.net", "aditude.io", "adklip.com", "admatic.com",
        "admanx.com", "admatic.de", "admatic.com.br"
    )

    /** Caminhos de anúncio dentro do próprio youtube.com. */
    private val YT_PATHS = listOf(
        "/pagead/", "/ptracking", "/error_204", "/get_endscreen",
        "/get_midroll_", "/annotations_invideo", "/api/att/get",
        "/api/stats/ads", "/api/stats/atr", "/api/stats/qoe",
        "/api/stats/watchtime", "/api/stats/playback", "/api/stats/perf",
        "/api/stats/ad", "/api/stats/pp", "/api/stats/itr",
        "/api/stats/bulle", "/api/stats/atr/", "/videoplayback?",
        "ptracking?", "pagead/viewthroughconversion"
    )

    /** Hosts do YouTube onde os caminhos acima se aplicam. */
    private fun isYoutubeHost(host: String): Boolean {
        val h = host.lowercase()
        return h == "youtube.com" || h.endsWith(".youtube.com") ||
            h == "youtu.be" || h.endsWith(".youtu.be") ||
            h == "youtube-nocookie.com" || h.endsWith(".youtube-nocookie.com") ||
            h == "ytimg.com" || h.endsWith(".ytimg.com") ||
            h == "ggpht.com" || h.endsWith(".ggpht.com")
    }

    fun hostOf(url: String): String {
        return try {
            java.net.URL(url).host.lowercase()
        } catch (e: Exception) { "" }
    }

    /** true se a URL é de anúncio/rastreador e deve ser bloqueada. */
    fun isBlocked(url: String): Boolean {
        val u = url.lowercase()
        val host = hostOf(u)
        if (host.isEmpty()) return false
        for (d in AD_HOSTS) {
            if (host == d || host.endsWith(".$d")) return true
        }
        if (isYoutubeHost(host)) {
            for (p in YT_PATHS) {
                if (u.contains(p)) return true
            }
            // endpoints de estatística de anúncio do player
            if (u.contains("/api/stats/") && (u.contains("ad") || u.contains("pp") ||
                    u.contains("atr") || u.contains("qoe") || u.contains("bulle"))) return true
        }
        return false
    }

    /** Domínios do YouTube em que vale reescrever o HTML com o script. */
    fun isYoutubePage(url: String): Boolean {
        val host = hostOf(url)
        return host == "youtube.com" || host.endsWith(".youtube.com") ||
            host == "m.youtube.com" || host == "music.youtube.com" ||
            host == "youtu.be"
    }

    /**
     * Script injetado no documento principal ANTES dos scripts do YouTube
     * (via reescrita do HTML) e de novo no onPageFinished como reforço.
     * Faz: limpeza da API youtubei, varredura de anúncios no DOM,
     * botão flutuante de download e some com a barra do YouTube
     * (o BlueTube tem a barra própria).
     */
    val PAGE_SCRIPT: String = """
(function(){try{
if(window.__bt)return;window.__bt=1;
var H=location.hostname||'';
var isYt=/(^|\.)youtube\.com$/.test(H)||/(^|\.)youtu\.be$/.test(H)||/(^|\.)youtube-nocookie\.com$/.test(H);
/* ---------- 0b) pagina sempre "visivel": impede o YouTube de
   pausar o video sozinho quando o app vai p/ PiP ou 2o plano
   (o controle real de fundo e o web.onPause nativo). */
try{Object.defineProperty(document,'hidden',{configurable:true,get:function(){return false;}});
Object.defineProperty(document,'visibilityState',{configurable:true,get:function(){return 'visible';}});
Object.defineProperty(document,'webkitHidden',{configurable:true,get:function(){return false;}});
Object.defineProperty(document,'webkitVisibilityState',{configurable:true,get:function(){return 'visible';}});}catch(e){}
/* ---------- 0c) retomador: quando o app vai p/ PiP ou 2o plano o
   player do YouTube pausa o video por causa de um evento de midia.
   Se o video estava tocando ate ~2.5s antes e houve evento de
   visibilidade nos ultimos 6s, retomamos UMA vez por evento.
   Pausa manual do usuario nao e afetada (sem hide recente). */
var btLastPlay=0,btHideEv=0,btResumed=0;
try{['visibilitychange','pagehide'].forEach(function(ev){
window.addEventListener(ev,function(){btHideEv=Date.now();},true);});}catch(e){}
setInterval(function(){try{
var v=document.querySelector('video');if(!v||v.ended)return;
if(!v.paused){btLastPlay=Date.now();return;}
if(v.paused&&v.currentTime>0.3&&btLastPlay&&Date.now()-btLastPlay<2500&&
btHideEv&&Date.now()-btHideEv<6000&&btResumed<btHideEv){
btResumed=Date.now();var p=v.play();if(p&&p.catch)p.catch(function(){});}
}catch(e){}},700);
/* ---------- 1) limpa campos de anuncio das respostas youtubei ---------- */
var ADK=['adPlacements','playerAds','adSlots','adSafetyReason','adBreakHeartbeatParams','playerLegacyDesktopYpcOffer','frameworkUpdates','playerLegacyDesktopWatchAds','adThrottling','adPreviewRenderer','playerOverlayRenderer','adSlotRenderer','adBadgeRenderer','adPreviewRenderer','playerLegacyDesktopYpcOffer'];
/* ---------- 0) 60fps: se o video tem formato 60fps ate 1080p,
   mantem so formatos 60fps com altura <=1080 — o player e
   obrigado a escolher 1080p60 (o sweet spot do GreenTuber:
   4K60 trava aparelhos medianos). Se so existir 60fps acima
   de 1080p, mantem todos os 60fps. Video sem nenhum 60fps
   nao e tocado. Audio e formatos sem fps ficam. */
function prefer60(sd){
if(!sd||typeof sd!=='object')return;
['formats','adaptiveFormats'].forEach(function(k){
var a=sd[k];if(!a||!a.length)return;
var has60=false,has60hd=false;
for(var i=0;i<a.length;i++){var f=a[i];
if(f&&typeof f==='object'&&(f.mimeType||'').indexOf('video/')===0){
var fp=parseFloat(f.fps)||0;
if(fp>=60){has60=true;if((f.height|0)<=1080)has60hd=true;}}}
if(!has60)return;
var cap=has60hd?1080:99999;
sd[k]=a.filter(function(f){
if(!f||typeof f!=='object')return true;
var m=f.mimeType||'';
if(m.indexOf('video/')!==0)return true; /* audio etc intacto */
var fps=parseFloat(f.fps)||0;
if(!(fps===0||fps>=60))return false; /* sem fps declarado: mantem */
return (f.height|0)<=cap;});});}
function clean(j,d){if(!j||typeof j!=='object'||d>12)return j;
if(Array.isArray(j)){for(var i=0;i<j.length;i++)clean(j[i],d+1);return j;}
if(j.streamingData)prefer60(j.streamingData);
for(var k in j){if(ADK.indexOf(k)>-1){delete j[k];continue;}clean(j[k],d+1);}
return j;}
function isApi(u){u=String(u||'');return u.indexOf('youtubei')>-1||/\/player(\?|$|\/)/.test(u)||u.indexOf('/browse?')>-1||u.indexOf('/next?')>-1||u.indexOf('/guide?')>-1||u.indexOf('/updated_metadata')>-1||u.indexOf('/att/get')>-1||u.indexOf('/get_midroll_')>-1;}
var of=window.fetch;
if(of){window.fetch=function(){var a=arguments;var u=a[0]&&a[0].url?a[0].url:a[0];
if(isApi(u)){return of.apply(this,a).then(function(r){try{return r.clone().text().then(function(t){try{var j=JSON.parse(t);clean(j,0);var h=new Headers(r.headers);h.delete('content-length');h.delete('content-encoding');return new Response(JSON.stringify(j),{status:r.status,statusText:r.statusText,headers:h});}catch(e){return r;}});}catch(e){return r;}});}
return of.apply(this,a);};}
try{var OO=XMLHttpRequest.prototype.open,OS=XMLHttpRequest.prototype.send;
XMLHttpRequest.prototype.open=function(m,u){this.__bt_u=String(u);return OO.apply(this,arguments);};
XMLHttpRequest.prototype.send=function(){var x=this;
x.addEventListener('readystatechange',function(){try{if(x.readyState===4&&isApi(x.__bt_u)){var j=JSON.parse(x.responseText);clean(j,0);var s=JSON.stringify(j);Object.defineProperty(x,'response',{configurable:true,value:s});Object.defineProperty(x,'responseText',{configurable:true,value:s});}}catch(e){}});
return OS.apply(this,arguments);};}catch(e){}
/* ---------- 2) esconde anuncios do DOM ---------- */
var SEL='ytd-ad-slot-renderer,ytd-compact-promoted-video-renderer,ytd-banner-promo-renderer,ytd-promoted-sparkles-web-renderer,ytd-promoted-video-renderer,ytd-in-feed-ad-layout-renderer,ytd-display-ad-layout-renderer,ytd-display-ad-renderer,ytd-statement-banner-renderer,ytm-promoted-video-renderer,ytm-promoted-sparkles-item-renderer,ytm-companion-slot-renderer,ytm-promo-video-renderer,ytm-in-feed-ad-layout-renderer,ytm-display-ad-renderer';
var last=0;
function sweep(){var n=Date.now();if(n-last<250)return;last=n;
var els=document.querySelectorAll(SEL);for(var i=0;i<els.length;i++){var e=els[i];if(e&&e.parentNode)e.parentNode.removeChild(e);}}
/* ---------- 3) esconde a barra do YouTube (BlueTube tem a dele) ---------- */
var TOPSEL='ytm-persistent-topbar,ytd-masthead,#masthead,.ytm-mobile-topbar-renderer,ytm-mobile-topbar-renderer,ytd-topbar-menu-button-renderer,ytm-header,ytm-header-bar,ytm-topbar,ytm-logo,.ytm-logo,ytd-topbar-renderer-masthead,ytm-mobile-menu-renderer';
/* CSS: esconder e mais confiavel que remover o no — o SPA do
   YouTube recria elementos o tempo todo e o display:none pega
   qualquer variante renderizada, sem quebrar a arvore do site */
function hideCss(){var s=document.getElementById('bt-hide');if(s)return;
s=document.createElement('style');s.id='bt-hide';
s.textContent=TOPSEL+'{display:none!important}';
(document.head||document.documentElement).appendChild(s);}
function hideTop(){var els=document.querySelectorAll(TOPSEL);for(var i=0;i<els.length;i++){var e=els[i];
if(e&&e.parentNode){var t=(e.textContent||'').slice(0,200);
if(!/cookie|consent|privacidade/i.test(t))e.parentNode.removeChild(e);}}}
/* ---------- 4) botao flutuante de download na pagina do video ---------- */
function injectDl(){
if(!isYt)return;
var w=location.href;
var isWatch=/watch\?/.test(w)||/^https?:\/\/youtu\.be\//.test(w)||/\/(shorts|live)\//.test(w);
var b=document.getElementById('bt-dl');
if(!isWatch){
if(b&&b.parentNode)b.parentNode.removeChild(b);
var p0=document.getElementById('bt-dlpop');if(p0&&p0.parentNode)p0.parentNode.removeChild(p0);
return;}
if(b)return; /* ja existe */
b=document.createElement('div');b.id='bt-dl';
b.style.cssText='position:fixed;right:12px;bottom:84px;z-index:2147483647;background:#1E63FF;color:#fff;font:600 13px/1 sans-serif;padding:10px 14px;border-radius:24px;box-shadow:0 4px 14px rgba(0,0,0,.4);cursor:pointer;user-select:none;-webkit-user-select:none;-webkit-tap-highlight-color:transparent;pointer-events:auto;';
b.textContent='⬇ BlueTube';
function closePop(){var p=document.getElementById('bt-dlpop');if(p&&p.parentNode)p.parentNode.removeChild(p);}
function btErr(msg){var e=document.getElementById('bt-err');if(e&&e.parentNode)e.parentNode.removeChild(e);
e=document.createElement('div');e.id='bt-err';e.textContent=msg;
e.style.cssText='position:fixed;left:50%;top:64px;transform:translateX(-50%);z-index:2147483647;background:rgba(180,30,30,.92);color:#fff;font:600 13px sans-serif;padding:10px 16px;border-radius:16px;pointer-events:none;white-space:nowrap;';
(document.body||document.documentElement).appendChild(e);
setTimeout(function(){if(e.parentNode)e.parentNode.removeChild(e);},3500);}
function pick(mode){try{
var bt=window.BlueTube;
if(bt&&typeof bt.download==='function'){bt.download(location.href,mode);}
else{btErr('Ponte de download indisponível — use o menu ⋮ do topo.');}
}catch(e){btErr('Erro ao chamar o download.');}}
b.addEventListener('click',function(ev){
if(ev&&ev.stopPropagation)ev.stopPropagation();
if(document.getElementById('bt-dlpop')){closePop();return;}
var p=document.createElement('div');p.id='bt-dlpop';
p.style.cssText='position:fixed;right:12px;bottom:134px;z-index:2147483647;background:#132A54;border:1px solid #2A4A7F;border-radius:14px;overflow:hidden;box-shadow:0 6px 18px rgba(0,0,0,.5);min-width:150px;';
var mk=function(t,m){var d=document.createElement('div');d.textContent=t;
d.style.cssText='padding:12px 18px;color:#E8EEF8;font:500 14px sans-serif;cursor:pointer;';
d.addEventListener('click',function(e2){if(e2&&e2.stopPropagation)e2.stopPropagation();closePop();pick(m);});
p.appendChild(d);};
mk('🎬 Baixar vídeo','video');mk('🎵 Só o áudio','audio');
(document.body||document.documentElement).appendChild(p);
document.addEventListener('click',function out(e3){
var p2=document.getElementById('bt-dlpop'),t=e3.target,inside=false;
while(t){if(t===p2||t===b){inside=true;break;}t=t.parentNode;}
if(!inside){closePop();document.removeEventListener('click',out,true);}},true);
});
(document.body||document.documentElement).appendChild(b);
}
/* ---------- 4b) SponsorBlock: pula trechos de publi sozinho ----------
   Consulta a API publica do SponsorBlock por video e salta o
   currentTime quando entra num trecho marcado (sponsor,
   selfpromo, intro, outro, preview, interaction). */
var SBID='',SBSEG=[],sbLbl=null;
function btVid(){var m=location.href.match(/[?&]v=([a-zA-Z0-9_-]{11})/);if(m)return m[1];
m=location.href.match(/\/(?:shorts|live)\/([a-zA-Z0-9_-]{11})/);return m?m[1]:'';}
function sbLoad(){var id=btVid();if(!id||id===SBID)return;SBID=id;SBSEG=[];
fetch('https://sponsor.ajay.app/api/skipSegments?videoID='+id+'&categories=%5B%22sponsor%22%2C%22selfpromo%22%2C%22intro%22%2C%22outro%22%2C%22preview%22%2C%22interaction%22%5D&actionTypes=%5B%22skip%22%5D')
.then(function(r){return r.json();})
.then(function(a){if(btVid()===id&&Array.isArray(a))SBSEG=a;}).catch(function(){});}
function sbTick(){try{
if(!isYt)return;
var v=document.querySelector('video.html5-main-video')||document.querySelector('video');
if(!v||!v.duration||v.duration<30)return;
if(!SBSEG.length)sbLoad();
var t=v.currentTime;
for(var i=0;i<SBSEG.length;i++){var s=SBSEG[i]&&SBSEG[i].segment;
if(s&&t>=s[0]&&t<s[1]-0.25){v.currentTime=s[1]+0.15;
if(!sbLbl){sbLbl=document.createElement('div');sbLbl.id='bt-sb';sbLbl.textContent='⏭ Pulando trecho (SponsorBlock)';
sbLbl.style.cssText='position:fixed;left:50%;top:64px;transform:translateX(-50%);z-index:2147483647;background:rgba(0,0,0,.72);color:#fff;font:600 12px sans-serif;padding:8px 14px;border-radius:16px;pointer-events:none;white-space:nowrap;';
(document.body||document.documentElement).appendChild(sbLbl);}
setTimeout(function(){if(sbLbl&&sbLbl.parentNode)sbLbl.parentNode.removeChild(sbLbl);sbLbl=null;},2200);
break;}}
}catch(e){}}
setInterval(sbTick,500);
/* ---------- 5) tela cheia: avisa o app e tem plano B via CSS ---------- */
var fakeOn=false,fsT=null;
function btNotify(s){try{if(window.BlueTube&&window.BlueTube.fs)window.BlueTube.fs(s);}catch(e){}}
function btFsCss(on){
var id='bt-fs',st=document.getElementById(id);
if(on){if(!st){st=document.createElement('style');st.id=id;
st.textContent='.html5-video-player,ytm-player,.player-container,#player,#movie_player{position:fixed!important;top:0!important;left:0!important;right:0!important;bottom:0!important;width:100%!important;height:100%!important;max-width:none!important;max-height:none!important;z-index:2147483647!important;background:#000!important}video{width:100%!important;height:100%!important;object-fit:contain!important}#bt-dl,#bt-dlpop,#bt-sb{display:none!important}';
(document.head||document.documentElement).appendChild(st);}}
else if(st)st.parentNode.removeChild(st);}
window.__btFakeOff=function(){fakeOn=false;btFsCss(false);btNotify('0');};
function fsWatch(){
if(window.__btFsWatch)return;window.__btFsWatch=1;
document.addEventListener('fullscreenchange',function(){btFsCss(false);btNotify(document.fullscreenElement?'1':'0');});
document.addEventListener('webkitfullscreenchange',function(){btFsCss(false);btNotify(document.webkitFullscreenElement?'1':'0');});
document.addEventListener('click',function(e){
var t=e.target;
while(t&&t.nodeType===1){
if(t.classList&&(t.classList.contains('ytp-fullscreen-button')||t.classList.contains('ytm-fullscreen-button'))){
if(fakeOn){fakeOn=false;btFsCss(false);btNotify('0');break;}
clearTimeout(fsT);
fsT=setTimeout(function(){
var fs=document.fullscreenElement||document.webkitFullscreenElement;
if(!fs){fakeOn=true;btFsCss(true);btNotify('fake');}
},900);
break;}
t=t.parentNode;}},true);}
/* ---------- 6) qualidade: pede ao player a melhor faixa ---------- */
function boostQ(){
try{
var els=document.querySelectorAll('ytm-player,movie_player,#movie_player');
for(var i=0;i<els.length;i++){var e=els[i];
var pl=e.player_||(typeof e.getPlayer==='function'&&e.getPlayer())||e;
var j=pl&&pl.j?pl.j:pl;
/* abre a faixa ate 4K: o auto do player escolhe a melhor
   resolucao E o maior fps (60fps) disponiveis na hora.
   hd2160 = teto 4K; videos menores caem na melhor opcao deles */
if(j&&j.setPlaybackQualityRange){j.setPlaybackQualityRange('hd2160');return;}
if(j&&j.setPlaybackQuality){j.setPlaybackQuality('hd2160');return;}}}
catch(e){}}
function go(){hideCss();sweep();hideTop();injectDl();fsWatch();
setTimeout(boostQ,1500);setTimeout(boostQ,4000);}
if(document.readyState==='loading'){document.addEventListener('DOMContentLoaded',go);}else{go();}
try{new MutationObserver(function(){hideCss();sweep();hideTop();injectDl();}).observe(document.documentElement,{childList:true,subtree:true});}catch(e){}
}catch(e){}})();
""".trimIndent()
}
