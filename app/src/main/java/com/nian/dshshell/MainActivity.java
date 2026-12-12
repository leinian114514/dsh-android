package com.nian.dshshell;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/**
 * DSH 手机壳：全屏 WebView 加载本机 127.0.0.1:3080 的 DeepSeek Harness。
 *
 * 为什么要在壳里拦截主文档：
 * DSH 前端用了 ES2024 的 Promise.withResolvers()，需要 Chrome 119+；
 * 本机系统 WebView 只有 117，会直接抛 TypeError 把整个前端打断，
 * 表现为「首页工作区列表一直转圈」。这里在 WebView 内部把主文档抓下来、
 * 就地注入 polyfill 再交给渲染引擎 —— 不走反代，Host / Origin / WebSocket
 * 全部保持原生，不会触发 DSH 的 host 信任校验。
 */
public class MainActivity extends Activity {

    private static final String TARGET = "http://127.0.0.1:3080/";

    /** 必须插在 <head> 之后、任何页面脚本之前。 */
    /**
     * 老 WebView 的补丁，**纯 JS 形式**（不依赖 document 的那部分先跑）。
     *
     * 为什么不能用「注入 HTML 到 head」那种做法：那条路走 `shouldInterceptRequest`，
     * 而一旦放行了带 token 的请求（为了不吞掉 302 的 Set-Cookie），
     * WebView 自己完成重定向之后**不会再把主文档回调给 shouldInterceptRequest** ——
     * 注入整段失效。实测 WebView 114 的机型上 `Promise.withResolvers` /
     * `AbortSignal.any` 双双 undefined，前端直接抛 TypeError、连接无限 retry，
     * 界面永远停在「选择一个工作区」。所以改由 `onPageStarted` 直接 evaluateJavascript。
     *
     * 版本门槛：`AbortSignal.any` 要 Chrome 116，`Promise.withResolvers` 要 Chrome 119。
     * WebView 114 两个都没有。凡是比 119 老的 WebView 都得靠这里兜。
     */
    static final String JS_POLYFILL = "(function(){"
            // —— 全局对象补齐（不碰 document，任何时机都能跑）——
            // ⚠️ 这里**不能**加「整个 IIFE 只跑一次」的守卫。踩过（2026-12-11）：
            //    为了防 setInterval 累积在开头加了 `if(window.__DSH_POLYFILL__)return`，
            //    结果 onPageStarted 那次注入时 document 还没建好、fixCss() 白跑，
            //    而 onPageFinished 的第二次注入被守卫直接挡掉，没人补救。
            //    表现：右侧「更多」点了没反应（侧栏 z-index 没修上）、下拉菜单跑到左上角。
            //    正确做法：polyfill 补全本身幂等（都有 typeof 判断），每次都跑；只守住周期性定时器。
            + "if(typeof Promise.withResolvers!=='function'){"
            + "Promise.withResolvers=function(){var a,b;var p=new Promise(function(x,y){a=x;b=y;});"
            + "return{promise:p,resolve:a,reject:b};};}"
            + "if(typeof AbortSignal.any!=='function'){"
            + "AbortSignal.any=function(sigs){"
            + "var c=new AbortController();var arr=Array.prototype.slice.call(sigs||[]);"
            + "var left=arr.length;"
            + "if(left===0)return c.signal;"
            + "arr.forEach(function(s){"
            + "if(!s)return;"
            + "if(s.aborted){c.abort(s.reason);return;}"
            + "s.addEventListener('abort',function(){c.abort(s.reason);},{once:true});"
            + "});"
            + "return c.signal;};}"
            + "if(typeof AbortSignal.timeout!=='function'){"
            + "AbortSignal.timeout=function(ms){var c=new AbortController();"
            + "setTimeout(function(){c.abort(new DOMException('TimeoutError','TimeoutError'));},ms);"
            + "return c.signal;};}"
            + "if(typeof Array.prototype.at!=='function'){"
            + "Array.prototype.at=function(n){n=Math.trunc(n)||0;if(n<0)n+=this.length;"
            + "return(n<0||n>=this.length)?undefined:this[n];};}"
            + "if(typeof Object.hasOwn!=='function'){"
            + "Object.hasOwn=function(o,k){return Object.prototype.hasOwnProperty.call(o,k);};}"
            + "if(typeof String.prototype.replaceAll!=='function'){"
            + "String.prototype.replaceAll=function(s,r){return this.split(s).join(r);};}"
            + "if(typeof structuredClone!=='function'){"
            + "structuredClone=function(v){return JSON.parse(JSON.stringify(v));};}"
            // —— 样式修正（需要 document，等它出来再插）——
            + "function fixCss(){"
            + "if(!document.head)return false;"
            + "if(!document.getElementById('dsh-shell-css')){"
            + "var s=document.createElement('style');s.id='dsh-shell-css';"
            // DSH 手机端的抽屉布局：drawerMask 是整屏遮罩，侧栏在它下面，
            // 手指点侧栏里的「对话 / 性情 / 记忆」实际命中的是遮罩，一关就弹回首页
            // （2026-12-10 真机实测）。旧版类名 .dsh-mobile-backdrop 在 0.2.2 已改名。
            //
            // 🛑 数值是 60/62，**不是** 9998/10001。踩过的坑（2026-12-11）：
            //    为了压过皮肤掺进来的规则，一开始直接给了 9998/10001 这种"足够大"的数。
            //    结果侧栏(10001) 盖住了 DSH 所有的浮层 —— portal 弹窗只有 1100、
            //    overlayLayer 只有 1000。表现就是点「更多」什么都不出来
            //    （浮层其实渲染好了：rect=[0,673,288,76]、visibility:visible，
            //    只是被同宽的侧栏整块盖住）。当时以为是前端 bug，白查了一轮。
            //    正解是**把这一组压回 DSH 浮层之下**，让层级天然正确：
            //      portal 1100 / overlayLayer 1000  ← DSH 自己的，不动
            //      sidebarCol 62                   ← 我只需要赢过遮罩
            //      drawerMask 60
            //    nav header/dock 是 21/22，所以 62 富余。**别再往上抬了。**
            + "s.textContent='.dsh-mobile-backdrop{z-index:59!important}'"
            + "+'[class*=drawerMask]{z-index:60!important}'"
            + "+'[class*=sidebarCol]{z-index:62!important}';"
            + "document.head.appendChild(s);}"
            // 🛑 光有 CSS 规则**不够**：实测算出来还是 60。原因是女仆皮肤也往 sidebarCol
            //    上掺了规则（body[data-dsh-maid-atelier] ... z-index:auto、内层 :not(...)
            //    z-index:2、data-maid-cordis-carrier z-index:40），加上 DSH 自己的
            //    .frame[data-sidebar-drawer] .sidebarCol{z-index:71}，叠下来把 !important 那条压掉了。
            //    内联 !important 才是唯一稳的（实测设上立刻就能点中侧栏行）；
            //    React 重建元素会冲掉内联样式，所以必须周期性重设。
            + "var cols=document.querySelectorAll('[class*=sidebarCol]');"
            + "for(var i=0;i<cols.length;i++){var c=cols[i];"
            + "if(c.style.getPropertyValue('z-index')!=='62')c.style.setProperty('z-index','62','important');}"
            + "var ms=document.querySelectorAll('[class*=drawerMask]');"
            + "for(var j=0;j<ms.length;j++){var m=ms[j];"
            + "if(m.style.getPropertyValue('z-index')!=='60')m.style.setProperty('z-index','60','important');}"
            // 注：portal / _moreMenu 这里**故意不再碰**。DSH 给的是 1100，
            // 比这里的 62/60 都高，天然就该在上面；额外去设反而会跟 DSH 抢层级。
            + "fixPortalPos();"
            + "return true;}"
            //
            // 🛑 2026-12-11：老 WebView 没有 CSS Anchor Positioning，浮层会掉到**左上角**。
            //    DSH 的浮层定位写在 CSS 里：
            //      ._portal{ top: max(var(--dsh-menu-window-top), calc(anchor(bottom) + 4px));
            //                bottom:12px; right:12px; z-index:1100 }
            //      ._portal[data-anchor-side="top"]{ top: var(--dsh-menu-window-top) }  /* =12px */
            //    `anchor()` 是 Chrome 125 才有的函数。算不出来的浏览器里这条声明整个失效，
            //    top 就落到 12px、left 落到 0 —— 也就是「菜单跑到左上角」。
            //    证据：同样这份前端，WebView 138 的机型上是正的，WebView 117 的是歪的
            //    ⇒ 不是前端写错，是浏览器能力不够。
            //    补法：**DSH 自己把方向写在浮层属性上了**（data-anchor-side / data-anchor-align），
            //    照着它用 JS 算位置写回内联样式即可。全程不猜。
            //    (window.CSS && CSS.supports('anchor-name: --a')) 为真的浏览器直接 return，
            //    绝不跟原生定位抢 —— 新机上必须一个像素都不动。
            + "function fixPortalPos(){"
            + "try{if(window.CSS&&CSS.supports&&CSS.supports('anchor-name: --a'))return;}catch(e){return;}"
            // ⚠️ 选择器必须覆盖**所有**浮层实现，不能只认一种类名。踩过（2026-12-11）：
            //    一开始只写了 [class*=_portal_70kcw_]，修好了「更多」「账号菜单」「访问模式」，
            //    但「选择模型」弹的是另一套（_7KE1Ra_menu，没有 _portal_ 前缀）—— 它照样
            //    贴在左上角。这正是「同一个操作散在多个入口、只改一处等于没改」那个老毛病。
            //    两套实现唯一的共同标记是 data-menu-material，用它。
            + "var ps=document.querySelectorAll('[data-menu-material],[class*=_portal_70kcw_]');"
            + "if(!ps.length)return;"
            + "var vw=innerWidth,vh=innerHeight,M=12;"
            + "for(var i=0;i<ps.length;i++){var p=ps[i];"
            + "if(getComputedStyle(p).position!=='fixed')continue;"
            + "var r=p.getBoundingClientRect();"
            + "if(r.width<4||r.height<4)continue;"
            // —— 找锚点：① 最近一次点击（浮层只能由点击触发，这个判据最硬）——
            + "var anchor=null;var tap=window.__dshTap;"
            + "if(tap&&tap.el&&tap.el.isConnected&&(Date.now()-tap.t)<3000){"
            + "anchor=tap.el.closest&&tap.el.closest('button,[role=button],[aria-haspopup],[aria-expanded]')||tap.el;}"
            // —— ② 兜底：展开着的菜单触发器（多个时取最后一个＝最近打开的）——
            + "if(!anchor){var as=document.querySelectorAll('[aria-haspopup][aria-expanded=true]');"
            + "for(var j=as.length-1;j>=0;j--){var ax=as[j].getBoundingClientRect();"
            + "if(ax.width>2&&ax.height>2){anchor=as[j];break;}}}"
            + "if(!anchor)continue;"
            + "var ar=anchor.getBoundingClientRect();if(ar.width<2||ar.height<2)continue;"
            // 签名：锚点/浮层/视口任一变了才重算，否则一次都不碰（避免跟 React 抢）
            + "var sig=[Math.round(ar.top),Math.round(ar.left),Math.round(ar.width),"
            + "Math.round(ar.height),Math.round(r.width),Math.round(r.height),vw,vh].join(',');"
            + "if(p.__dshSig===sig)continue;"
            + "p.__dshSig=sig;"
            + "var w=r.width,h=r.height;"
            + "var side=p.getAttribute('data-anchor-side')||'bottom';"
            + "var align=p.getAttribute('data-anchor-align')||'start';"
            + "var below=ar.bottom+4,above=ar.top-h-4,top;"
            + "if(side==='top'){top=(above>=M)?above:below;}"
            + "else{top=(below+h<=vh-M)?below:above;}"
            + "if(top<M)top=M;"
            + "if(top+h>vh-M)top=Math.max(M,vh-M-h);"
            + "var left=(align==='end')?(ar.right-w):ar.left;"
            + "if(left<M)left=M;"
            + "if(left+w>vw-M)left=Math.max(M,vw-M-w);"
            + "p.style.setProperty('top',Math.round(top)+'px','important');"
            + "p.style.setProperty('left',Math.round(left)+'px','important');"
            + "p.style.setProperty('bottom','auto','important');"
            + "p.style.setProperty('right','auto','important');"
            // DSH 用这个属性表示「浮层要和锚点一样宽」，老浏览器里它也是空的，一并补上
            + "if(p.hasAttribute('data-match-anchor-width'))"
            + "p.style.setProperty('width',Math.round(ar.width)+'px','important');"
            + "}}"
            //
            // 记下每一次点击 —— fixPortalPos() 靠它找锚点。
            // 用 window 标记守住，避免重复 addEventListener（capture 阶段，先于 React 的冒泡处理）。
            + "if(!window.__DSH_TAP_HOOK__){"
            + "try{document.addEventListener('click',function(e){"
            + "window.__dshTap={el:e.target,t:Date.now()};},true);"
            // 🛑 2026-12-13 审计 P1-11：旗标必须放在 addEventListener **成功之后**。
            //    原来是「先置位、再 try」—— document 还没建好时 catch 把异常吞了、
            //    旗标却已经置了，于是 onPageFinished 那次补注入被守卫直接挡掉，
            //    `window.__dshTap` 永远不存在，fixPortalPos() 失去最硬的锚点判据
            //    （只剩 [aria-expanded=true] 兜底，部分弹窗还是会跑偏）。
            //    这正是下面那段注释里骂过的同一个坑 —— 换了个位置又踩了一次。
            //    就算不小心多绑一次也无害：`__dshTap` 是覆盖写，不是累积。
            + "window.__DSH_TAP_HOOK__=1;}catch(e){}}"
            // ⚠️ 这里**不能**加「整个 IIFE 只跑一次」的守卫。
            //    踩过（2026-12-11）：为了防 setInterval 累积，在 IIFE 开头加了
            //    `if(window.__DSH_POLYFILL__)return` —— 结果 onPageStarted 那次注入时
            //    document 还没建好、fixCss() 白跑，而 onPageFinished 的第二次注入被这个
            //    守卫直接挡掉，没人补救。表现是：右侧「更多」点了没反应（侧栏 z-index 没修上）、
            //    下拉菜单跑到左上角（遮罩 z-index 没修上）。
            //    正确做法：polyfill 补全本身是幂等的（都有 typeof 判断），每次都跑没关系；
            //    只把「周期性定时器」那一个守住，别让它重复设。
            + "if(!fixCss()){var n=0;var t=setInterval(function(){if(fixCss()||++n>200)clearInterval(t);},50);}"
            + "if(!window.__DSH_FIXCSS_TIMER__){window.__DSH_FIXCSS_TIMER__=1;setInterval(fixCss,400);}"
            + "})();";

    /** 旧版注入路径用的 HTML 片段（保留：能拦到主文档时一并塞进去，省一次 JS 往返）。 */
    private static final String POLYFILL =
            "<script>" + JS_POLYFILL + "</script>";

    /** persona 风格栏（base64 内嵌 JS，运行时解码后插入 HTML）。 */
    private static final String PSBAR_B64 = "KGZ1bmN0aW9uKCl7CmlmKHdpbmRvdy5fX1BTX0JBUl9fKXJldHVybjt3aW5kb3cuX19QU19CQVJfXz0xOwp2YXIgQVBJPSIvcGVyc29uYS1zd2l0Y2hlci9hcGkiOwp2YXIgc3RhdGU9e2l0ZW1zOltdLGN1cnJlbnQ6IiIsb3BlbjpmYWxzZX07CmZ1bmN0aW9uIGVsKGcsYyx0KXt2YXIgZD1kb2N1bWVudC5jcmVhdGVFbGVtZW50KGcpO2lmKGMpZC5zdHlsZS5jc3NUZXh0PWM7aWYodCE9PXVuZGVmaW5lZClkLnRleHRDb250ZW50PXQ7cmV0dXJuIGQ7fQp2YXIgYmFyPWVsKCJkaXYiLCJkaXNwbGF5OmZsZXg7Z2FwOjZweDtwYWRkaW5nOjVweCAxMHB4O2FsaWduLWl0ZW1zOmNlbnRlcjtvdmVyZmxvdy14OmF1dG87Iik7CnZhciBwaWxsPWVsKCJidXR0b24iLCJiYWNrZ3JvdW5kOiMyYTJkMzM7Ym9yZGVyOjFweCBzb2xpZCAjM2EzZTQ2O2NvbG9yOiNkZGQ7Ym9yZGVyLXJhZGl1czo5OTlweDtwYWRkaW5nOjRweCAxMnB4O2ZvbnQtc2l6ZToxMnB4O3doaXRlLXNwYWNlOm5vd3JhcDsiKTsKcGlsbC50ZXh0Q29udGVudD0i6aOO5qC8IjsKYmFyLmFwcGVuZENoaWxkKHBpbGwpOwp2YXIgcGFuZWw9ZWwoImRpdiIsInBvc2l0aW9uOmZpeGVkO2xlZnQ6MDtyaWdodDowO2JvdHRvbTowO21heC1oZWlnaHQ6NjJ2aDtvdmVyZmxvdy15OmF1dG87YmFja2dyb3VuZDojMWMxZjI0O2JvcmRlci10b3A6MXB4IHNvbGlkICMzYTNlNDY7cGFkZGluZzoxMnB4O3otaW5kZXg6MjAwMDA7ZGlzcGxheTpub25lOyIpOwpmdW5jdGlvbiB1cGQoKXt2YXIgYz1udWxsO2Zvcih2YXIgaT0wO2k8c3RhdGUuaXRlbXMubGVuZ3RoO2krKyl7aWYoc3RhdGUuaXRlbXNbaV0ua2V5PT09c3RhdGUuY3VycmVudCl7Yz1zdGF0ZS5pdGVtc1tpXTticmVhazt9fXBpbGwudGV4dENvbnRlbnQ9IumjjuagvCDCtyAiKyhjP2MubmFtZToi6buY6K6kIikrIiDilr4iO30KZnVuY3Rpb24gcmVuZGVyKCl7cGFuZWwuaW5uZXJIVE1MPSIiO3ZhciBoPWVsKCJkaXYiLCJkaXNwbGF5OmZsZXg7anVzdGlmeS1jb250ZW50OnNwYWNlLWJldHdlZW47YWxpZ24taXRlbXM6Y2VudGVyO21hcmdpbi1ib3R0b206MTBweDsiKTtoLmFwcGVuZENoaWxkKGVsKCJzcGFuIiwiY29sb3I6I2VlZTtmb250LXNpemU6MTRweDtmb250LXdlaWdodDo2MDA7Iiwi6aOO5qC85qGj5L2NIikpO3ZhciB4PWVsKCJidXR0b24iLCJiYWNrZ3JvdW5kOm5vbmU7Ym9yZGVyOm5vbmU7Y29sb3I6Izg4ODtmb250LXNpemU6MjBweDtwYWRkaW5nOjAgNHB4OyIsIsOXIik7eC5vbmNsaWNrPWZ1bmN0aW9uKCl7c3RhdGUub3Blbj0wO3BhbmVsLnN0eWxlLmRpc3BsYXk9Im5vbmUiO307aC5hcHBlbmRDaGlsZCh4KTtwYW5lbC5hcHBlbmRDaGlsZChoKTtzdGF0ZS5pdGVtcy5mb3JFYWNoKGZ1bmN0aW9uKGl0KXt2YXIgYj1lbCgiYnV0dG9uIiwiZGlzcGxheTpibG9jazt3aWR0aDoxMDAlO3RleHQtYWxpZ246bGVmdDtiYWNrZ3JvdW5kOiIrKGl0LmtleT09PXN0YXRlLmN1cnJlbnQ/IiMyZDRhMzUiOiIjMjQyNzJkIikrIjtib3JkZXI6MXB4IHNvbGlkICIrKGl0LmtleT09PXN0YXRlLmN1cnJlbnQ/IiMzZjdhNTIiOiIjMzMzNjNkIikrIjtjb2xvcjojZGRkO2JvcmRlci1yYWRpdXM6OHB4O3BhZGRpbmc6OXB4IDEycHg7bWFyZ2luLWJvdHRvbTo2cHg7Zm9udC1zaXplOjEzcHg7Iik7Yi50ZXh0Q29udGVudD1pdC5uYW1lKyhpdC5jaGFycz8iIMK3ICIraXQuY2hhcnMrIiDlrZciOiIiKTtiLm9uY2xpY2s9ZnVuY3Rpb24oKXtmZXRjaChBUEkrIi9zd2l0Y2giLHttZXRob2Q6IlBPU1QiLGhlYWRlcnM6eyJjb250ZW50LXR5cGUiOiJhcHBsaWNhdGlvbi9qc29uIn0sYm9keTpKU09OLnN0cmluZ2lmeSh7a2V5Oml0LmtleSxtb2RlOiJmdWxsIn0pfSkudGhlbihmdW5jdGlvbihyKXtyZXR1cm4gci5qc29uKCk7fSkudGhlbihmdW5jdGlvbihqKXtpZihqLm9rKXtzdGF0ZS5jdXJyZW50PWl0LmtleTtyZW5kZXIoKTt1cGQoKTt9fSkuY2F0Y2goZnVuY3Rpb24oKXt9KTt9O3BhbmVsLmFwcGVuZENoaWxkKGIpO30pO30KZnVuY3Rpb24gbG9hZCgpe2ZldGNoKEFQSSsiL2xpc3QiKS50aGVuKGZ1bmN0aW9uKHIpe3JldHVybiByLmpzb24oKTt9KS50aGVuKGZ1bmN0aW9uKGope2lmKCFqLm9rKXJldHVybjtzdGF0ZS5pdGVtcz0oai5yZXN1bHQmJmoucmVzdWx0Lml0ZW1zKXx8W107c3RhdGUuY3VycmVudD0oai5yZXN1bHQmJmoucmVzdWx0LmN1cnJlbnQpfHwiIjtyZW5kZXIoKTt1cGQoKTt9KS5jYXRjaChmdW5jdGlvbigpe30pO30KZnVuY3Rpb24gcGxhY2UoKXtpZihiYXIucGFyZW50Tm9kZSlyZXR1cm4gdHJ1ZTt2YXIgZWQ9ZG9jdW1lbnQucXVlcnlTZWxlY3RvcignW2NvbnRlbnRlZGl0YWJsZT0idHJ1ZSJdJyk7aWYoIWVkKXJldHVybiBmYWxzZTt2YXIgaG9zdD1lZDtmb3IodmFyIGk9MDtpPDYmJmhvc3QucGFyZW50Tm9kZTtpKyspe2hvc3Q9aG9zdC5wYXJlbnROb2RlO3ZhciBjbj0oaG9zdC5nZXRBdHRyaWJ1dGUmJmhvc3QuZ2V0QXR0cmlidXRlKCJjbGFzcyIpKXx8IiI7aWYoY24uaW5kZXhPZigiY29tcG9zZXIiKT49MClicmVhazt9aWYoIWhvc3R8fCFob3N0LnBhcmVudE5vZGUpcmV0dXJuIGZhbHNlO2hvc3QucGFyZW50Tm9kZS5pbnNlcnRCZWZvcmUoYmFyLGhvc3QpO3JldHVybiB0cnVlO30Kc2V0SW50ZXJ2YWwoZnVuY3Rpb24oKXtwbGFjZSgpO30sMTUwMCk7CnBpbGwub25jbGljaz1mdW5jdGlvbigpe3N0YXRlLm9wZW49IXN0YXRlLm9wZW47cGFuZWwuc3R5bGUuZGlzcGxheT1zdGF0ZS5vcGVuPyJibG9jayI6Im5vbmUiO2lmKHN0YXRlLm9wZW4pbG9hZCgpO307CmRvY3VtZW50LmFkZEV2ZW50TGlzdGVuZXIoImNsaWNrIixmdW5jdGlvbihlKXtpZihzdGF0ZS5vcGVuJiYhcGFuZWwuY29udGFpbnMoZS50YXJnZXQpJiYhYmFyLmNvbnRhaW5zKGUudGFyZ2V0KSl7c3RhdGUub3Blbj0wO3BhbmVsLnN0eWxlLmRpc3BsYXk9Im5vbmUiO319KTsKZnVuY3Rpb24gYm9vdCgpe2lmKGRvY3VtZW50LmJvZHkpZG9jdW1lbnQuYm9keS5hcHBlbmRDaGlsZChwYW5lbCk7ZWxzZSBzZXRUaW1lb3V0KGJvb3QsMjAwKTt9CmJvb3QoKTsKbG9hZCgpOwp9KSgpOw==";

    private WebView web;

    /** 内嵌运行时：自己解 rootfs、自己起 proot，不再依赖 Termux。 */
    private DshRuntime runtime;

    /**
     * WebView 是不是真的进到 dsh 首页了。
     *
     * 加这个是因为实测遇到过：`web.loadUrl(tokenUrl)` 调了、日志也打了「拿到 token URL」，
     * 但 WebView 一直停在启动提示页（CDP 里 url 还是 about:blank），点哪都没反应 ——
     * 表现就是永远「正在启动 DSH…」。用 Page.navigate 手动推同一个地址却又好好的，
     * 所以判定是那一次 loadUrl 丢失，靠 onPageFinished 回收状态、必要时重推一次。
     */
    private volatile boolean pageReady = false;
    /**
     * 🛑 Activity 是否已经销毁。
     *
     * 为什么必须有：`bootSequence()` 跑在独立线程里，它会做「解压 1~3 分钟 → 自检 40 秒 →
     * 最多 90 轮 × 2 秒的重试」，全程**没有任何取消机制**。而 `onDestroy()` 会把
     * `web` 置成 null。于是「首次启动还没跑完就按返回键」这种最常见操作会走到：
     *   主线程跑到 `runOnUiThread(() -> web.loadUrl(u))` → `web` 已是 null → NPE 崩进程。
     * 而且不是崩一次就算 —— 解压回调每吐一行都会 `uiWaiting(...)`，销毁后第一个回调就炸。
     *
     * 所有「从后台线程回到 UI 线程写 web」的地方都要先看这个标志。
     */
    private volatile boolean destroyed = false;

    /** 把启动过程的日志刷到等待页上 —— 卡在哪一步，屏幕上就能看见。 */
    private void uiWaiting(final String html) {
        runOnUiThread(() -> showWaiting(html));
    }

    private static String esc(String s) {
        return String.valueOf(s)
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setFlags(
                WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        registerUsbWatcher();
        ensureStoragePermission();
        maybeAskPhotoTree();

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        // 🛑 审计 P1-3：这两个默认关掉。
        //    开着的话，只要页面里出现一个指向 file:///sdcard/... 或
        //    file:///data/data/com.nian.dshshell/... 的链接（或一次 XSS 改 location），
        //    WebView 就会把本机文件**显示**出来 —— 虽然 XHR 读不了，但看见就够了
        //    （token 文件、shared_prefs、/sdcard 下任意用户文件）。
        //    本 App 的所有页面都来自 http://127.0.0.1，不需要 file/content 访问。
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        // 本机页面不需要弹新窗口，关掉减少攻击面
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setLoadsImagesAutomatically(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        // 🛑 2026-12-11：这两个**必须关**，否则页面里的浮层（下拉菜单/选择器）会错位。
        //    实测 WebView 117：点「手机」下拉，菜单跑到屏幕左下角而不是按钮下方。
        //    原因是 setLoadWithOverviewMode(true) 会把页面缩放去适应宽度，
        //    而前端用 `position:fixed` + `getBoundingClientRect()` 算菜单坐标时拿到的是
        //    CSS 像素、实际渲染是缩放后的像素，两者一错位菜单就飞了。
        //    页面自己带 viewport meta，不需要 WebView 再缩放一次。
        s.setUseWideViewPort(false);
        s.setLoadWithOverviewMode(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        // 本机就是 http，没有 https 页面可混，留 ALWAYS_ALLOW 只会放宽将来引入 https 时的边界
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                // 🛑 审计 P1-3 / P1-4：
                //   ① 这个壳是 Theme.NoTitleBar.Fullscreen + hideBars()，**没有地址栏**。
                //      放行任意 http(s) 就等于能载入一个外观仿 DSH 的外部页面，用户分不出来 —— 壳内钓鱼。
                //   ② 原来 `return false` 会把 file:// 放给 WebView 自己处理，配合
                //      setAllowFileAccess 能显示本机任意可读文件。
                // 现在：本机地址交回 WebView 自己走；外部 http(s) 丢给系统浏览器（有地址栏）；
                // 其余协议（file:/content:/javascript:）一律挡掉。
                if (isLocalDshUrl(url)) return false;
                if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                    try {
                        android.content.Intent i = new android.content.Intent(
                                android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url));
                        i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(i);
                    } catch (Exception e) {
                        android.util.Log.w("DSHSHELL", "外部链接打不开: " + e.getClass().getSimpleName());
                    }
                }
                return true;
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                // 🛑 2026-12-11 实测崩溃：渲染进程 OOM/被杀时，如果这里不处理并返回 true，
                //    Android 会直接干掉整个 app，日志里是
                //      Abort message: '[FATAL:crashpad_client_linux.cc(732)]
                //        Render process (16688)'s crash wasn't handled by all associated
                //        webviews, triggering application crash.'
                //    用户看到的就是「打开就闪退」。
                // 正确做法：返回 true 表示「我处理了」，然后把死掉的 WebView 整个换掉 ——
                //    已经崩过的 WebView 实例不能复用（再 loadUrl 也没用）。
                android.util.Log.w("DSHSHELL", "WebView 渲染进程挂了，重建一个");
                try {
                    if (web == view) {
                        web = null;
                        rebuildWebView();
                    }
                } catch (Exception e) {
                    android.util.Log.w("DSHSHELL", "重建 WebView 失败: " + e.getMessage());
                }
                return true;
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                // 🛑 这里是补丁的**主通道**，别再依赖 shouldInterceptRequest。
                //    原因见 JS_POLYFILL 的注释：放行 token 请求之后，302 重定向到 "/"
                //    的那次主文档不会回调 shouldInterceptRequest，注入会整段失效。
                //    失效后的表现有两条，都很像「别处的 bug」：
                //      ① 老 WebView（114）缺 Promise.withResolvers / AbortSignal.any，
                //         前端抛 TypeError、连接无限 retry，永远停在「选择一个工作区」；
                //      ② 侧栏点不动、一点就被弹回首页 —— 全屏遮罩 .dsh-mobile-backdrop
                //         盖住了侧边栏，z-index 修正没能注入。
                if (isLocalDshUrl(url)) {
                    view.evaluateJavascript(JS_POLYFILL, null);
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                // 只认「真落到 dsh 首页」这一种完成；启动提示页是 data:/about:blank，不算数
                if (isLocalDshUrl(url)) {
                    pageReady = true;
                    // 再补一次：onPageStarted 那次可能赶在 document 建好之前，
                    // 而前端此时也可能已经因为缺 API 崩过一轮。这里补上让重试能自愈。
                    view.evaluateJavascript(JS_POLYFILL, null);
                }
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                // 只处理主文档的 GET，其余资源放行
                if (!request.isForMainFrame() || !"GET".equals(request.getMethod())) return null;
                String url = request.getUrl().toString();
                if (!isLocalDshUrl(url)) return null;
                // 🛑 带 token 的那次请求必须让 WebView 自己走。
                //    它是「token → 302 重定向 → /」的会话交换，而 Set-Cookie 是在那个 302 上设的。
                //    这里要是自己拿 HttpURLConnection 去请求（它会自动跟随重定向），就把重定向吃掉了：
                //    WebView 拿到的是一坨首页 HTML、cookie 却一条都没有，前端每个 API 都 401。
                //    放行之后 WebView 自己完成交换，紧接着对 "/" 的那次请求再进来注入 polyfill —— 两全。
                if (url.contains("token=")) return null;
                HttpURLConnection c = null;
                try {
                    c = (HttpURLConnection) new URL(url).openConnection();
                    // 关键：不要压缩，否则拿到的是 gzip 字节流
                    c.setRequestProperty("Accept-Encoding", "identity");
                    c.setConnectTimeout(10000);
                    c.setReadTimeout(15000);
                    int code = c.getResponseCode();
                    // 🛑 2026-12-13 审计 P1-6：原来这里直接 `return null` 就走了，没 disconnect
                    //    ⇒ 每个非 200 的主文档请求泄漏一条连接。finally 里统一关。
                    if (code != 200) return null;
                    // 原来 `in.close()` 摆在循环后面，`read()` 一抛异常就跳过它，同样泄漏。
                    // 改成 try-with-resources。
                    String html;
                    try (InputStream in = c.getInputStream()) {
                        ByteArrayOutputStream bos = new ByteArrayOutputStream();
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                        html = new String(bos.toByteArray(), StandardCharsets.UTF_8);
                    }

                    String psbar = new String(android.util.Base64.decode(PSBAR_B64, android.util.Base64.DEFAULT), StandardCharsets.UTF_8);
                    String allInject = POLYFILL + "<script>" + psbar + "</script>";
                    String injected;
                    if (html.contains("<head")) {
                        injected = html.replaceFirst("(?i)<head[^>]*>", "$0" + allInject);
                    } else {
                        injected = allInject + html;
                    }
                    return new WebResourceResponse(
                            "text/html", "utf-8",
                            new ByteArrayInputStream(injected.getBytes(StandardCharsets.UTF_8)));
                } catch (Exception e) {
                    android.util.Log.e("DSHSHELL", "intercept failed: " + e);
                    return null;
                } finally {
                    if (c != null) {
                        try {
                            c.disconnect();
                        } catch (Throwable ignored) {
                            // 已经断了
                        }
                    }
                }
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage cm) {
                // 🛑 只在 debug 构建打。发布版打的话，网页里的 console 内容（可能含对话正文、
                //    请求体）会全部落进 logcat，任何有 adb 的 app 都能读 log。
                if (BuildConfig.DEBUG) {
                    android.util.Log.e("DSHCONSOLE",
                            cm.messageLevel() + " " + cm.message() + " @" + cm.lineNumber());
                }
                return true;
            }
        });
        // 🛑 同上：调试通道只给 debug 构建。release 开着等于把 WebView 完全暴露给
        //    `chrome://inspect`，连进来就能注入 JS、读写本机页面。
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG);

        setContentView(web);
        hideBars();
        bootSequence();
        maybeStartFloating();
        maybeStartShizuku();
    }

    /**
     * 起 Shizuku 执行通道。
     *
     * 不直接调 `ShizukuExec.start()` 是因为 app 刚启动时 Shizuku 的 binder 往往**还没就绪**
     * （尤其它是靠 adb starter 拉起来的，进程比我们先/后不定）。用 binder 到达监听最稳，
     * 到了再起本地服务 + 要授权；服务没起来就只记一行日志，不影响壳本身。
     */
    private void maybeStartShizuku() {
        try {
            rikka.shizuku.Shizuku.addRequestPermissionResultListener((code, result) -> {
                if (code == ShizukuExec.REQ_SHIZUKU
                        && result == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    markRishReady();
                    toast("Shizuku 已授权，手机上的 bash 现在有 shell 权限了");
                }
            });
            if (ShizukuExec.available()) {
                afterShizukuReady();
            }
            rikka.shizuku.Shizuku.addBinderReceivedListenerSticky(() -> runOnUiThread(this::afterShizukuReady));
        } catch (Throwable t) {
            android.util.Log.w("DSHSHELL", "maybeStartShizuku: " + t);
        }
    }

    private void afterShizukuReady() {
        try {
            if (ShizukuExec.granted()) {
                markRishReady();
                android.util.Log.i("DSHSHELL", "Shizuku 已授权，rish 通道开启");
            } else {
                ShizukuExec.request();
                toast("请求 Shizuku 授权（同意后手机上的 bash 就能读写 Android/data 了）");
            }
        } catch (Throwable t) {
            android.util.Log.w("DSHSHELL", "afterShizukuReady: " + t);
        }
    }

    /**
     * 写 READY 标记 —— `bash` shim 看到它才走 rish。
     *
     * 为什么要这个文件而不是让 shim 每次试一下 rish：`rish` 背后是
     * `app_process` 加载 dex，每次启动都是几十毫秒到几百毫秒的开销。
     * 每个命令都先试一次会明显拖慢，而且没授权时会吐一堆 timeout 噪音。
     */
    private void markRishReady() {
        try {
            java.io.File f = DshRuntime.rishReadyFile(this);
            java.io.File dir = f.getParentFile();
            if (dir != null && !dir.isDirectory()) dir.mkdirs();
            if (!f.exists() && !f.createNewFile()) {
                android.util.Log.w("DSHSHELL", "READY 标记写不进去");
            }
        } catch (Throwable t) {
            android.util.Log.w("DSHSHELL", "markRishReady: " + t);
        }
    }

    /**
     * 启动序列：先探活本地 3080；不通就把 APK 里带的 rootfs 解出来，用内嵌 proot 拉起 DSH。
     *
     * 不再依赖 Termux —— 之前那条链的死穴是：Termux 一旦被系统划掉就进入 stopped 状态，
     * 任何后台 intent 都拉不起它，壳只能干等两分钟然后失败。
     */
    private void bootSequence() {
        showWaiting("正在检查本地服务…");
        new Thread(() -> {
            try {
                if (probe(1500)) {
                    runOnUiThread(() -> safeLoadUrl(TARGET));
                    return;
                }

                runtime = new DshRuntime(MainActivity.this);
                uiWaiting("首次启动：正在解压运行时…<br>约 1~3 分钟，别退出");
                runtime.ensureExtracted(line -> uiWaiting(esc(line)));

                // 自检：内嵌 bionic node 能不能把 dsh 的 bin.js 跑起来
                uiWaiting("自检：node + dsh …");
                StringBuilder sb = new StringBuilder();
                Process chk = runtime.start(Arrays.asList("--version"),
                        line -> sb.append(line).append('\n'));
                boolean finished = chk.waitFor(40, TimeUnit.SECONDS);
                if (!finished) chk.destroy();
                String selfTest = sb.toString().trim();
                if (selfTest.isEmpty()) {
                    uiWaiting("自检失败：node 没有任何输出。"
                            + "<br><br>把这一步拍给我，我看 logcat 里的 DSHNODE。");
                    return;
                }
                uiWaiting("自检通过（dsh " + esc(selfTest) + "）<br>正在启动 DSH…");

                // dsh web 起来时会打一行带 token 的 URL，WebView 必须用那个地址，
                // 直接访问 http://127.0.0.1:3080/ 会被回 401。
                final java.util.concurrent.atomic.AtomicReference<String> tokenUrl =
                        new java.util.concurrent.atomic.AtomicReference<>();
                runtime.start(Arrays.asList(
                        "--profile", "web",
                        "--host", "127.0.0.1",
                        "--port", String.valueOf(DshRuntime.PORT),
                        "--no-open"), line -> {
                    java.util.regex.Matcher m =
                            java.util.regex.Pattern.compile("(https?://[^\\s]*token=[^\\s&]+)").matcher(line);
                    if (m.find() && tokenUrl.get() == null) {
                        final String u = m.group(1);
                        // 🛑 审计 P1-11：stdout 是**外部输入**（dsh 自己、插件、以及它执行的
                        //    命令的回显都在里面）。只要出现一条 `http://别处/?…token=…`，
                        //    原来会直接把 WebView 导航过去。这里必须校验 host 是本机。
                        if (!isLocalDshUrl(u)) {
                            android.util.Log.w("DSHSHELL",
                                    "日志里这条 URL 不是本机地址，忽略");
                            return;
                        }
                        tokenUrl.set(u);
                        // 🛑 审计 P0-1：**不能把带 token 的完整 URL 打进 logcat**。
                        //    token 是 DSH 的唯一会话凭证，而本 App 带 bash→rish 通道，
                        //    拿到 token 等于拿到本机 shell。而代码里又明确教用户
                        //    「把屏幕拍给我」求助 —— 一拍日志/截图 token 就出去了。
                        //    只记端口，够定位问题；真要调试就装 debug 版。
                        if (BuildConfig.DEBUG) {
                            android.util.Log.i("DSHSHELL", "拿到 token URL: " + u);
                        } else {
                            android.util.Log.i("DSHSHELL", "已拿到 token URL（端口 " + DshRuntime.PORT + "）");
                        }
                        runOnUiThread(() -> safeLoadUrl(u));
                    }
                });

                int retries = 0;
                for (int i = 0; i < 90; i++) {          // 最多等 3 分钟
                    // 🛑 页面已经死了就别再等了 —— 否则这个循环会白跑满 3 分钟，
                    //    期间每轮还往一个 null 的 web 上摸（审计 P0-3）。
                    if (destroyed) return;
                    Thread.sleep(2000);
                    final String u = tokenUrl.get();
                    if (u != null) {
                        // 拿到地址了，但页面没真加载出来 —— 实测会偶发丢一次 loadUrl，
                        // 这时别再干等，把同一个地址再推一遍（token 可重用）。
                        if (!pageReady && retries < 3) {
                            retries++;
                            android.util.Log.w("DSHSHELL", "首页没加载出来，重推第 " + retries + " 次");
                            runOnUiThread(() -> safeLoadUrl(u));
                            continue;
                        }
                        return;                          // 已经从日志里拿到地址并加载了
                    }
                    if (probe(1500)) {
                        runOnUiThread(() -> safeLoadUrl(TARGET));
                        return;
                    }
                }
                uiWaiting("DSH 没能在 3 分钟内起来。<br><br>"
                        + "关掉本应用重开一次；如果反复失败，把屏幕上一步的内容拍给我。");
            } catch (Exception e) {
                uiWaiting("启动出错：<br><pre style='text-align:left;font-size:12px;white-space:pre-wrap'>"
                        + esc(String.valueOf(e)) + "</pre>");
            }
        }, "boot").start();
    }

    /** 探活：能连上并且返回 200/302/401 就算服务在。 */
    private boolean probe(int timeoutMs) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(TARGET).openConnection();
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            c.setRequestProperty("Accept-Encoding", "identity");
            int code = c.getResponseCode();
            return code == 200 || code == 302 || code == 401;
        } catch (Exception e) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /**
     * 判断一个 URL 是不是「本机 DSH」的地址。
     *
     * 🛑 不能用 `startsWith("http://127.0.0.1:" + PORT)` —— 两个真坑（审计 P1-10 / P1-12）：
     *   ① **userinfo 绕过**：`http://127.0.0.1:3080@evil.com/` 前缀完全匹配，
     *      但 `Uri.getHost()` 是 `evil.com`，那段只是用户名密码。用它做前缀判断，
     *      等于把「外部内容」当成本地页面放行（SSRF + 壳内钓鱼）。
     *   ② **端口没带分隔符**：`127.0.0.1:30800` 也命中 3080 的前缀。
     * 另外 DSH 打印出来的地址可能是 `localhost` 或 `[::1]` 形式（`--host` 只约束监听地址，
     * 不约束它打印什么），认三种写法才不会让 polyfill 注入整段失效。
     */
    static boolean isLocalDshUrl(String url) {
        if (url == null) return false;
        try {
            android.net.Uri u = android.net.Uri.parse(url);
            if (!"http".equalsIgnoreCase(u.getScheme())) return false;
            String host = u.getHost();
            if (host == null) return false;
            if (!host.equals("127.0.0.1") && !host.equals("localhost") && !host.equals("::1")) {
                return false;
            }
            return u.getPort() == DshRuntime.PORT;
        } catch (Exception e) {
            return false;
        }
    }

    /** 显示一个居中的提示页。
     *
     * 🛑 2026-12-11：页脚挂一条固定的「非官方」声明。
     *   为什么挂这儿：这个页面是 App 启动后**第一眼**看到的东西
     *   （检查服务 / 解压运行时 / 自检 / 启动 DSH 全都走它），
     *   比图标角标更能说清「这不是 DeepSeek 官方出的」。
     *   ⚠️ body 是 flex 居中，页脚必须 position:fixed 脱离流，
     *      否则会跟 msg 一起被居中挤成一团。
     */
    private void showWaiting(String msg) {
        // 🛑 销毁后一律不写。boot 线程可能在 Activity 死掉之后还在吐进度（解压/自检/重试），
        //    这里不挡住就是主线程 NPE。
        if (destroyed || web == null) return;
        String html = "<html><head><meta name='viewport' content='width=device-width,initial-scale=1'>"
                + "<style>html,body{height:100%;margin:0}"
                + "body{background:#151517;color:#a8b0bd;font-family:-apple-system,sans-serif;"
                + "display:flex;align-items:center;justify-content:center;text-align:center;"
                + "padding:28px;line-height:1.9;font-size:15px}"
                + ".foot{position:fixed;left:0;right:0;bottom:20px;text-align:center;"
                + "font-size:11px;line-height:1.6;color:#6b7280;letter-spacing:.02em;padding:0 20px}"
                + "</style></head>"
                + "<body><div>" + msg + "</div>"
                + "<div class='foot'>DSH 手机版 · 第三方开源客户端<br>非 DeepSeek 官方出品</div>"
                + "</body></html>";
        web.loadDataWithBaseURL(null, html, "text/html", "utf-8", null);
    }

    /**
     * 安全地导航 —— **所有从后台线程发起的 loadUrl 都必须走这里**。
     *
     * `onDestroy()` 会把 `web` 置 null，而 boot 线程不做取消就继续跑，
     * 直接 `web.loadUrl(...)` 会在主线程抛 NPE。
     */
    private void safeLoadUrl(String url) {
        if (destroyed || web == null || url == null) return;
        try {
            web.loadUrl(url);
        } catch (Exception e) {
            android.util.Log.w("DSHSHELL", "loadUrl 失败: " + e.getClass().getSimpleName());
        }
    }

    /**
     * 渲染进程崩了之后把界面整个重建。
     *
     * 为什么是 `recreate()` 而不是「就地 new 一个 WebView」：
     * WebView 的全套配置（设置项、WebViewClient、注入时机）都在 `onCreate()` 里，
     * 在这儿再抄一份就是「同一个操作散在多个入口」的老毛病 —— 以后改配置必漏一处。
     * `recreate()` 让整套初始化原样重走一遍，代价只是重建一次 Activity。
     */
    private void rebuildWebView() {
        runOnUiThread(() -> {
            try {
                recreate();
            } catch (Exception e) {
                android.util.Log.w("DSHSHELL", "重建界面失败: " + e.getMessage());
            }
        });
    }

    private void hideBars() {
        View d = getWindow().getDecorView();
        d.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideBars();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            // 只 startTracking，**返回 false 不消费** —— 短按音量键照常调音量，
            // 长按才会走到 onKeyLongPress 去开悬浮球。
            event.startTracking();
            return false;
        }
        if (keyCode == KeyEvent.KEYCODE_BACK && web != null && web.canGoBack()) {
            web.goBack();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    /** 长按音量上键：开关悬浮球。这是全 app 唯一的悬浮窗入口。 */
    @Override
    public boolean onKeyLongPress(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            toggleFloating();
            return true;
        }
        return super.onKeyLongPress(keyCode, event);
    }

    private static final int REQ_OVERLAY = 1001;

    /**
     * 开/关悬浮球。
     *
     * 两件事必须先过：
     *  ① 「显示在其他应用上层」—— 没有这个，addView 到 WindowManager 会直接抛 BadTokenException；
     *  ② 「所有文件访问」—— 要读写别的应用的私有目录就得要它，Android 11+ 没有它进不了
     *     /sdcard/Android/data/<别的包>/。这条不阻塞悬浮球，只是顺手提醒。
     *
     * 开关放在「长按音量上键」是为了不占界面：手机上全屏跑 DSH 时，任何常驻按钮都是干扰。
     */
    private void toggleFloating() {
        if (FloatingService.alive) {
            stopService(new Intent(this, FloatingService.class));
            toast("悬浮球已关闭");
            return;
        }
        if (!Settings.canDrawOverlays(this)) {
            toast("请先允许「显示在其他应用上层」");
            try {
                startActivityForResult(new Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName())), REQ_OVERLAY);
            } catch (Exception e) {
                toast("打不开权限页：" + e);
            }
            return;
        }
        // 注：这里原先会检查并引导开「所有文件访问」(MANAGE_EXTERNAL_STORAGE)。
        // 现在不需要了 —— 见 <uses-permission> 附近的说明：第三方 app 拿了这个权限
        // 也进不了 /sdcard/Android/data/，真正的通道是 Shizuku。
        Intent it = new Intent(this, FloatingService.class);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(it);
        else startService(it);
        toast("悬浮球已开启：拖到边上，点一下展开 DSH");
    }

    private void toast(String s) {
        runOnUiThread(() -> Toast.makeText(this, s, Toast.LENGTH_SHORT).show());
    }

    /**
     * 从系统权限页回来后的处理。
     *
     * 🛑 审计 P1-1：原来**整个类里没有 onActivityResult**。
     *    后果：第一次长按开悬浮球 → 跳「显示在其他应用上层」→ 用户点了同意 → 回到 App，
     *    一片安静，球不出现。用户得再长按一次才行 —— 多数人不会想到，会以为功能坏了。
     *    （`startActivityForResult(..., REQ_OVERLAY)` 明明传了 requestCode，却没人接。）
     */
    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_OVERLAY) {
            if (Settings.canDrawOverlays(this)) {
                toast("已允许悬浮窗");
                maybeStartFloating();
            } else {
                toast("没拿到悬浮窗权限");
            }
            return;
        }
        // 相册目录选择器回来了：把授权的树 URI 永久记住，然后跑一次同步
        if (requestCode == REQ_SAF && resultCode == RESULT_OK && data != null && data.getData() != null) {
            Uri tree = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(tree,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
                getSharedPreferences(PhotoBridge.PREF_NAME, MODE_PRIVATE).edit()
                        .putString(PhotoBridge.PREF_TREE, tree.toString()).apply();
                android.util.Log.i("DSHSHELL", "相册目录已授权: " + tree);
                toast("相册目录已授权");
                refreshPhotos();
            } catch (Throwable t) {
                android.util.Log.w("DSHSHELL", "保存相册目录授权失败: " + t);
            }
        }
    }

    /**
     * 只要「显示在其他应用上层」已经授过，每次打开 app 就把悬浮球挂上。
     *
     * 为什么不靠手势当主入口：`input keyevent --longpress` 实测**触发不了**
     * onKeyLongPress（系统要的是 startTracking + 分发长按超时，adb 造不出这个序列），
     * 而且让用户记一个「长按音量上键」本身就是隐性成本。改成「有权限就自动开」之后，
     * 用户只要在设置里点过一次，之后每次打开都在。长按音量上键仍然保留当手动开关。
     */
    private void maybeStartFloating() {
        if (FloatingService.alive) return;
        if (!Settings.canDrawOverlays(this)) return;
        try {
            Intent it = new Intent(this, FloatingService.class);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(it);
            else startService(it);
        } catch (Exception e) {
            android.util.Log.w("DSHSHELL", "maybeStartFloating: " + e);
        }
    }

    /**
     * WebView 必须跟着 Activity 的生命周期走。
     *
     * 漏掉这两个回调的后果不是「卡一点」而是**整块画面变全黑**：
     * CDP 里 DOM 好端端在（body 背景 rgb(21,21,23)、对话框 h=268 都在），
     * uiautomator 也能拿到节点，可 `screencap` 出来一个非零像素都没有，
     * 只有让页面 reload 一次画面才回来。也就是说 WebView 的渲染/合成被暂停后没被恢复。
     *
     * 实测触发点：force-stop 后立刻 am start；以及点开「添加一个 API Key」
     * 那个弹窗、软键盘弹出又收起之后。两者都会走一次近似「暂停」的路径。
     */
    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) {
            web.onResume();
            // 兜底重绘：正常情况下是空操作，只在合成器没跟上时把画面推回来
            web.invalidate();
        }
    }

    @Override
    protected void onPause() {
        if (web != null) web.onPause();
        super.onPause();
    }

    /** 外接存储监听器；null 表示没注册成功（不影响主流程）。 */
    private BroadcastReceiver usbWatcher;

    /** 申请相册访问权限用的 requestCode。 */
    private static final int REQ_MEDIA = 4211;

    /** 拉系统文件选择器选相册目录用的 requestCode。 */
    private static final int REQ_SAF = 4212;

    /**
     * 第一次启动时弹一次「选相册目录」。
     *
     * 为什么非得让人点一次：Android 16 上 targetSdk 28 的 app 拿不到 MediaStore
     * （权限 granted 但查询 0 行），直接读 /sdcard 是 EACCES ——
     * SAF 是唯一不按 targetSdk 区别对待的存储通道，而它必须由用户选一次目录。
     * 选完 `takePersistableUriPermission`，之后每次启动都能自己遍历，不用再点。
     */
    private void maybeAskPhotoTree() {
        if (PhotoBridge.savedTree(this) != null) return;
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
            try {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
                startActivityForResult(i, REQ_SAF);
            } catch (Throwable t) {
                android.util.Log.w("DSHSHELL", "拉起相册目录选择器失败: " + t);
            }
        }, 6000);
    }


    /** 后台线程跑一次相册同步，别阻塞 UI。 */
    private void refreshPhotos() {
        DshRuntime rt = runtime;
        if (rt == null) return;
        new Thread(() -> {
            try {
                int n = PhotoBridge.sync(MainActivity.this, rt.homeDir());
                android.util.Log.i("DSHSHELL", "相册桥：复制 " + n + " 张");
            } catch (Throwable t) {
                android.util.Log.w("DSHSHELL", "相册桥失败: " + t);
            }
        }, "photo-bridge").start();
    }

    /**
     * 申请相册访问权限。
     *
     * Android 13+ 用 `READ_MEDIA_IMAGES`，12 及以下用 `READ_EXTERNAL_STORAGE`。
     * **注意 Manifest 里那条 READ_EXTERNAL_STORAGE 带 `maxSdkVersion=32`**，
     * 所以 API 33+ 上它整条被忽略 —— 必须走 READ_MEDIA_IMAGES，否则一条权限都没有
     * （实测 Android 16 上 node 读 /sdcard 直接 EACCES）。
     *
     * 用户拒绝也无所谓：只是相册桥拿不到图，别的功能不受影响。
     */
    private void ensureStoragePermission() {
        try {
            String perm = Build.VERSION.SDK_INT >= 33
                    ? "android.permission.READ_MEDIA_IMAGES"
                    : android.Manifest.permission.READ_EXTERNAL_STORAGE;
            boolean granted = checkSelfPermission(perm)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
            if (!granted) requestPermissions(new String[]{perm}, REQ_MEDIA);
        } catch (Throwable t) {
            android.util.Log.w("DSHSHELL", "申请相册权限失败: " + t);
        }
    }

    /**
     * 监听外接存储的挂载 / 卸载，插上 U 盘就立刻刷新清单。
     *
     * ## 为什么用动态广播
     * · `StorageManager.registerListener()` 是 @SystemApi，普通 app 调不了
     * · `ACTION_MEDIA_*` 从 Android 7 起限制的是**静态**注册的隐式广播，
     *   代码里动态注册（registerReceiver）不受这条限制
     *
     * ## 为什么还额外听 USB 广播
     * MEDIA_MOUNTED 只在**分区真正挂好**之后才发；有些设备（尤其相机、MTP 设备）
     * 根本不挂载分区，只有 USB_DEVICE_ATTACHED。两条都听着，哪种插上都能触发重扫。
     *
     * 重扫失败不影响任何东西 —— 这份清单纯粹是给 AI 的提示文件。
     */
    private void registerUsbWatcher() {
        if (usbWatcher != null) return;
        usbWatcher = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                // 广播到的这一刻分区可能还没就绪，等 800ms 再扫
                new android.os.Handler(android.os.Looper.getMainLooper())
                        .postDelayed(MainActivity.this::refreshUsbList, 800);
            }
        };
        try {
            IntentFilter media = new IntentFilter();
            media.addAction(Intent.ACTION_MEDIA_MOUNTED);
            media.addAction(Intent.ACTION_MEDIA_UNMOUNTED);
            media.addAction(Intent.ACTION_MEDIA_REMOVED);
            media.addAction(Intent.ACTION_MEDIA_EJECT);
            media.addDataScheme("file");
            registerReceiver(usbWatcher, media);

            IntentFilter usb = new IntentFilter();
            usb.addAction("android.hardware.usb.action.USB_DEVICE_ATTACHED");
            usb.addAction("android.hardware.usb.action.USB_DEVICE_DETACHED");
            registerReceiver(usbWatcher, usb);
        } catch (Throwable t) {
            android.util.Log.w("DSHSHELL", "注册外接存储监听失败: " + t);
            usbWatcher = null;
        }
    }

    /** 插拔外接设备时重扫一次清单。写入入口只有 DshRuntime.writeUsbInfo() 一处。 */
    private void refreshUsbList() {
        DshRuntime rt = runtime;
        if (rt == null) return;
        try {
            rt.writeUsbInfo();
        } catch (Throwable t) {
            android.util.Log.w("DSHSHELL", "刷新 USB 清单失败: " + t);
        }
    }

    @Override
    protected void onDestroy() {
        // ⚠️ 顺序很重要：先立旗，再拆 web。
        // 反过来的话，boot 线程有可能正好在这两步之间拿到一个「非 null 但已 destroy」的 web。
        destroyed = true;
        // 反注册必须在 super.onDestroy 之前，否则 Activity 泄漏（系统会报 leaked IntentReceiver）
        if (usbWatcher != null) {
            try {
                unregisterReceiver(usbWatcher);
            } catch (Throwable ignored) {
                // 没注册成功时走到这里也正常
            }
            usbWatcher = null;
        }
        if (web != null) {
            web.loadUrl("about:blank");
            web.destroy();
            web = null;
        }
        // 停止 proot 的条件（审计 P1-6）：
        //   原来无条件 `runtime.stop()`，于是「开着悬浮球按返回键退出主界面」会把 DSH 进程杀掉，
        //   而 FloatingService 是前台服务、进程还活着 ⇒ 点开小窗连不上 3080 ⇒ 一片黑，
        //   而且小窗的 WebViewClient 没有错误页，用户只会看到白屏不知道该干什么。
        // 现在：只要悬浮球还在（`FloatingService.alive`），就留着 proot 继续给它用；
        // 只有「真正退出且没开悬浮球」才回收，避免后台白占内存。
        if (runtime != null && !FloatingService.alive) {
            runtime.stop();
            runtime = null;
        }
        super.onDestroy();
    }
}
