  try{window.chrome=window.chrome||{runtime:{}};}catch(e){}
  try{if(navigator.serviceWorker){Object.defineProperty(navigator.serviceWorker,'register',{configurable:false,value:function(){return Promise.reject(new Error('ServiceWorker disabled in web wallpaper'));}});}}catch(e){}
  try{['WebSocket','EventSource','RTCPeerConnection','webkitRTCPeerConnection','WebTransport','RTCDataChannel'].forEach(function(k){if(k in window){Object.defineProperty(window,k,{configurable:false,writable:false,value:function(){throw new Error('Disabled in web wallpaper');}});}});}catch(e){}
  try{
    var __isFrameEl=function(el){return !!(el&&el.tagName&&/^(iframe|frame)$/i.test(el.tagName));};
    var __stripSrcdoc=function(node){
      if(!node||node.nodeType!==1)return;
      if(__isFrameEl(node)&&node.hasAttribute&&node.hasAttribute('srcdoc')){
        try{node.removeAttribute('srcdoc');}catch(e){}
        try{if(node.parentNode)node.parentNode.removeChild(node);}catch(e){}
      }
      if(node.querySelectorAll){
        var fs=node.querySelectorAll('iframe[srcdoc],frame[srcdoc]');
        for(var i=0;i<fs.length;i++){
          try{fs[i].removeAttribute('srcdoc');}catch(e){}
          try{if(fs[i].parentNode)fs[i].parentNode.removeChild(fs[i]);}catch(e){}
        }
      }
    };
    if(window.HTMLIFrameElement&&HTMLIFrameElement.prototype){
      Object.defineProperty(HTMLIFrameElement.prototype,'srcdoc',{configurable:false,get:function(){return '';},set:function(){throw new Error('iframe srcdoc disabled in web wallpaper');}});
      ['contentWindow','contentDocument'].forEach(function(prop){
        var d=Object.getOwnPropertyDescriptor(HTMLIFrameElement.prototype,prop);
        if(d&&d.get&&d.configurable){
          Object.defineProperty(HTMLIFrameElement.prototype,prop,{configurable:false,enumerable:d.enumerable,get:function(){return null;}});
        }
      });
    }
    var __natSetAttr=Element.prototype.setAttribute;
    if(typeof __natSetAttr==='function'){
      Object.defineProperty(Element.prototype,'setAttribute',{configurable:false,writable:false,value:function(name,val){if(__isFrameEl(this)&&String(name||'').toLowerCase()==='srcdoc')return;return __natSetAttr.call(this,name,val);}});
    }
    var __natSetAttrNs=Element.prototype.setAttributeNS;
    if(typeof __natSetAttrNs==='function'){
      Object.defineProperty(Element.prototype,'setAttributeNS',{configurable:false,writable:false,value:function(ns,name,val){if(__isFrameEl(this)&&String(name||'').toLowerCase()==='srcdoc')return;return __natSetAttrNs.call(this,ns,name,val);}});
    }
    var __natSetAttrNode=Element.prototype.setAttributeNode;
    if(typeof __natSetAttrNode==='function'){
      Object.defineProperty(Element.prototype,'setAttributeNode',{configurable:false,writable:false,value:function(attr){if(__isFrameEl(this)&&attr&&String(attr.name||'').toLowerCase()==='srcdoc')return null;return __natSetAttrNode.call(this,attr);}});
    }
    if(typeof MutationObserver==='function'&&document){
      new MutationObserver(function(muts){
        for(var i=0;i<muts.length;i++){
          var m=muts[i];
          if(m.type==='attributes'&&m.attributeName&&m.attributeName.toLowerCase()==='srcdoc'){__stripSrcdoc(m.target);}
          else if(m.addedNodes){for(var j=0;j<m.addedNodes.length;j++){__stripSrcdoc(m.addedNodes[j]);}}
        }
      }).observe(document.documentElement||document,{childList:true,subtree:true,attributes:true,attributeFilter:['srcdoc']});
    }
  }catch(e){}
  var __muted=!!cfg.muted;
  var __vol=(typeof cfg.volume==='number'&&isFinite(cfg.volume))?Math.max(0,Math.min(1,cfg.volume)):1;
  var __paused=!!cfg.paused;
  window.wallpaperEngine_paused=__paused;
  var __bakeMode=!!cfg.bakeMode,__bakeStepped=false;
  var __bakeAudio=__bakeMode&&!!cfg.bakeAudio,__bakeCapOn=false,__bakeAudioThrottle=false,__bakeAudioThrottleFps=4,__bakeNonSilentSeen=false;
  var __bakeCtxSeq=1,__bakeMediaCtx=null,__bakeCapNodes=[];
  var __ctxCap=new WeakMap(),__ctxHasSource=new WeakMap(),__ctxInternal=new WeakSet();
  var __elPageOwned=new WeakSet(),__elBakeAttached=new WeakSet(),__elBakePending=new WeakSet();
  var __fps=__bakeMode?0:((typeof cfg.fps==='number'&&cfg.fps>0&&cfg.fps<=240)?cfg.fps:0);
  var __rafFps=__bakeMode?0:((typeof cfg.rafFps==='number'&&cfg.rafFps>=0&&cfg.rafFps<=240)?cfg.rafFps:__fps);
  var __natPerfNow=(window.performance&&typeof performance.now==='function')?performance.now.bind(performance):function(){return Date.now();};
  var __NatDate=window.Date,__natDateNow=__NatDate.now.bind(__NatDate);
  var __vPerfNow=0,__vDateNow=0,__vNudgeEl=null,__vNudgeFlip=false;
  if(__bakeMode){
    try{if(window.performance){Object.defineProperty(window.performance,'now',{configurable:true,writable:true,value:function(){return __bakeStepped?__vPerfNow:__natPerfNow();}});}}catch(e){}
    try{
      var __VDate=function(){
        if(arguments.length===0){
          var t=__bakeStepped?__vDateNow:__natDateNow();
          if(!(this instanceof __VDate))return new __NatDate(t).toString();
          return new __NatDate(t);
        }
        if(!(this instanceof __VDate))return __NatDate.apply(null,arguments);
        if(arguments.length===1)return new __NatDate(arguments[0]);
        if(arguments.length===2)return new __NatDate(arguments[0],arguments[1]);
        if(arguments.length===3)return new __NatDate(arguments[0],arguments[1],arguments[2]);
        if(arguments.length===4)return new __NatDate(arguments[0],arguments[1],arguments[2],arguments[3]);
        if(arguments.length===5)return new __NatDate(arguments[0],arguments[1],arguments[2],arguments[3],arguments[4]);
        if(arguments.length===6)return new __NatDate(arguments[0],arguments[1],arguments[2],arguments[3],arguments[4],arguments[5]);
        return new __NatDate(arguments[0],arguments[1],arguments[2],arguments[3],arguments[4],arguments[5],arguments[6]);
      };
      __VDate.prototype=__NatDate.prototype;
      __VDate.UTC=__NatDate.UTC;
      __VDate.parse=__NatDate.parse;
      __VDate.now=function(){return __bakeStepped?__vDateNow:__natDateNow();};
      try{Object.setPrototypeOf(__VDate,__NatDate);}catch(e){}
      window.Date=__VDate;
    }catch(e){}
  }
  var __fill=(typeof cfg.fill==='number')?cfg.fill:2;
  var __renderScale=(typeof cfg.renderScale==='number'&&isFinite(cfg.renderScale))?Math.max(0.25,Math.min(1,cfg.renderScale)):1;
  var __natDpr=(typeof window.devicePixelRatio==='number'&&isFinite(window.devicePixelRatio)&&window.devicePixelRatio>0)?window.devicePixelRatio:1;
  try{Object.defineProperty(window,'devicePixelRatio',{configurable:true,enumerable:true,get:function(){return Math.max(0.5,__natDpr*__renderScale);}});}catch(e){}
  window.__mirageSetRenderScale=function(s){var next=(typeof s==='number'&&isFinite(s))?Math.max(0.25,Math.min(1,s)):1;if(Math.abs(next-__renderScale)<0.001)return;__renderScale=next;try{window.dispatchEvent(new Event('resize'));}catch(e){}};
  var __posX=(typeof cfg.posX==='number'&&isFinite(cfg.posX))?Math.max(0,Math.min(1,cfg.posX)):0.5,__posY=(typeof cfg.posY==='number'&&isFinite(cfg.posY))?Math.max(0,Math.min(1,cfg.posY)):0.5,__zoom=1,__previewTf=false,__lastAspect=-1;
  function __videoNaturalAspect(){
    try{
      var vs=document.querySelectorAll('video');
      for(var i=0;i<vs.length;i++){var v=vs[i];if(v&&v.videoWidth>0&&v.videoHeight>0)return v.videoWidth/v.videoHeight;}
    }catch(e){}
    return 0;
  }
  function __reportContentAspect(){
    var aspect=0;
    if(__stageActive&&__stageW>0&&__stageH>0)aspect=__stageW/__stageH;
    else if(__hasVideo)aspect=__videoNaturalAspect();
    if(!(typeof aspect==='number'&&isFinite(aspect)&&aspect>0))aspect=0;
    if(Math.abs(aspect-__lastAspect)>0.002){
      __lastAspect=aspect;
      try{if(window.__mirageAudioHost&&typeof window.__mirageAudioHost.setContentAspect==='function')window.__mirageAudioHost.setContentAspect(aspect);}catch(e){}
    }
  }
  function __blocked(){return __muted||__paused;}
  function __localAssetUrl(raw){
    if(typeof raw!=='string'||raw.slice(0,5).toLowerCase()!=='file:')return raw;
    try{var u=new URL(raw);var base=(window.location&&window.location.origin&&window.location.origin!=='null')?window.location.origin:'__MIRAGE_VIRTUAL_ORIGIN__';return base+'/__mirage_local?path='+encodeURIComponent(decodeURIComponent(u.pathname||''));}catch(e){return raw;}
  }
  function __rewriteCss(v){return typeof v==='string'?v.replace(/file:[^\s'")]+/gi,function(u){return __localAssetUrl(u.trim());}):v;}
  try{['background','backgroundImage'].forEach(function(k){var d=Object.getOwnPropertyDescriptor(CSSStyleDeclaration.prototype,k);if(d&&d.get&&d.set){Object.defineProperty(CSSStyleDeclaration.prototype,k,{configurable:d.configurable,enumerable:d.enumerable,get:d.get,set:function(v){d.set.call(this,__rewriteCss(v));}});}});}catch(e){}
  var __mp=window.HTMLMediaElement&&HTMLMediaElement.prototype;
  var __mutedDesc=__mp?Object.getOwnPropertyDescriptor(__mp,'muted'):null;
  var __volDesc=__mp?Object.getOwnPropertyDescriptor(__mp,'volume'):null;
  var __mediaSet=new Set(),__mediaMuted=new WeakMap(),__mediaVol=new WeakMap(),__streams=[],__hasVideo=false;
  function __readMuted(el){try{return __mutedDesc&&__mutedDesc.get?!!__mutedDesc.get.call(el):!!el.muted;}catch(e){return false;}}
  function __writeMuted(el,v){try{if(__mutedDesc&&__mutedDesc.set)__mutedDesc.set.call(el,!!v);else el.muted=!!v;}catch(e){}}
  function __readVol(el){try{var v=__volDesc&&__volDesc.get?Number(__volDesc.get.call(el)):Number(el.volume);return isFinite(v)?Math.max(0,Math.min(1,v)):1;}catch(e){return 1;}}
  function __writeVol(el,v){try{var c=Math.max(0,Math.min(1,v));if(__volDesc&&__volDesc.set)__volDesc.set.call(el,c);else el.volume=c;}catch(e){}}
  function __syncMediaEl(el){
    if(!__mp||!(el instanceof HTMLMediaElement))return;
    if(el.tagName==='VIDEO'){__hasVideo=true;if(el.videoWidth>0&&el.videoHeight>0)__reportContentAspect();}
    if(!__mediaMuted.has(el))__mediaMuted.set(el,__readMuted(el));
    if(!__mediaVol.has(el))__mediaVol.set(el,__readVol(el));
    __mediaSet.add(el);
    var b=__blocked();
    if(__bakeAudio){
      if(!__elPageOwned.has(el)&&!__elBakeAttached.has(el)){
        __writeMuted(el,true);
        __writeVol(el,0);
        if(!__elBakePending.has(el)){
          __elBakePending.add(el);
          Promise.resolve().then(function(){
            __elBakePending.delete(el);
            if(!__elPageOwned.has(el)&&!__elBakeAttached.has(el)){__ensureMediaBakeAttached(el);}
            __syncMediaEl(el);
            if(!__blocked()&&(el.autoplay||el.__wrPlayReq)&&el.paused&&!el.ended&&!(el.tagName==='AUDIO'&&__muted)){
              __ignore(__natPlay?__natPlay.call(el):el.play());
            }
          });
        }
      }else{
        __writeMuted(el,b?true:!!__mediaMuted.get(el));
        __writeVol(el,b?0:__mediaVol.get(el));
      }
    }else{
      __writeMuted(el,b?true:!!__mediaMuted.get(el));
      __writeVol(el,b?0:(__mediaVol.get(el)*__vol));
    }
    if(b&&el.tagName==='AUDIO'&&!el.paused&&typeof __natPause==='function'){el.__wrMutedPause=true;el.__wrHostPause=true;try{__natPause.call(el);}catch(e){}el.__wrHostPause=false;}
    __reportAudioActive();
  }
  if(__mp&&__mutedDesc&&__mutedDesc.get&&__mutedDesc.set&&__mutedDesc.configurable){
    try{Object.defineProperty(__mp,'muted',{configurable:true,enumerable:__mutedDesc.enumerable,get:function(){if(__mediaMuted.has(this))return !!__mediaMuted.get(this);return __mutedDesc.get.call(this);},set:function(v){var pending=__bakeAudio&&!__elPageOwned.has(this)&&!__elBakeAttached.has(this);__mediaMuted.set(this,!!v);__mediaSet.add(this);__writeMuted(this,(__blocked()||pending)?true:!!v);__reportAudioActive();}});}catch(e){}
  }
  if(__mp&&__volDesc&&__volDesc.get&&__volDesc.set&&__volDesc.configurable){
    try{Object.defineProperty(__mp,'volume',{configurable:true,enumerable:__volDesc.enumerable,get:function(){if(__mediaVol.has(this))return __mediaVol.get(this);return __volDesc.get.call(this);},set:function(v){var c=Math.max(0,Math.min(1,Number(v)));if(!isFinite(c))c=1;var pending=__bakeAudio&&!__elPageOwned.has(this)&&!__elBakeAttached.has(this);__mediaVol.set(this,c);__mediaSet.add(this);var attached=__bakeAudio&&(__elPageOwned.has(this)||__elBakeAttached.has(this));__writeVol(this,(__blocked()||pending)?0:(attached?c:(c*__vol)));__reportAudioActive();}});}catch(e){}
  }
  if(__mp&&typeof __mp.play==='function'){
    var __natPlay=__mp.play,__natPause=__mp.pause;
    __mp.play=function(){
      this.__wrPlayReq=true;
      __syncMediaEl(this);
      if(__bakeAudio&&!__elPageOwned.has(this)&&!__elBakeAttached.has(this)){
        __writeMuted(this,true);
        var self=this,playArgs=arguments;
        var pb=Promise.resolve().then(function(){
          if(!__elPageOwned.has(self)&&!__elBakeAttached.has(self)){__ensureMediaBakeAttached(self);}
          __syncMediaEl(self);
          if(__paused||(__muted&&self.tagName==='AUDIO')){if(__muted&&self.tagName==='AUDIO')self.__wrMutedPause=true;__reportAudioActive();return;}
          return __natPlay.apply(self,playArgs);
        });
        if(pb&&typeof pb.then==='function'){pb.then(__reportAudioActive,__reportAudioActive);}
        return pb;
      }
      if(__paused||(__muted&&this.tagName==='AUDIO')){if(__muted&&this.tagName==='AUDIO')this.__wrMutedPause=true;__reportAudioActive();return Promise.resolve();}
      var p=__natPlay.apply(this,arguments);
      if(p&&typeof p.then==='function'){p.then(__reportAudioActive,__reportAudioActive);}else{__reportAudioActive();}
      return p;
    };
    __mp.pause=function(){if(!this.__wrHostPause){this.__wrPlayReq=false;this.__wrMutedPause=false;}var r=__natPause.apply(this,arguments);__reportAudioActive();return r;};
  }
  if(typeof window.Audio==='function'){
    try{
      var __NatAudio=window.Audio;
      var __WrappedAudio=function(src){var el=arguments.length?new __NatAudio(src):new __NatAudio();__syncMediaEl(el);return el;};
      __WrappedAudio.prototype=__NatAudio.prototype;
      try{Object.setPrototypeOf(__WrappedAudio,__NatAudio);}catch(e){}
      window.Audio=__WrappedAudio;
    }catch(e){}
  }
  try{document.addEventListener('loadstart',function(e){var t=e&&e.target;if(t&&(t.tagName==='AUDIO'||t.tagName==='VIDEO'))__syncMediaEl(t);},true);}catch(e){}
  try{document.addEventListener('play',function(e){__syncMediaEl(e.target);},true);}catch(e){}
  try{['playing','pause','volumechange'].forEach(function(ev){document.addEventListener(ev,__reportAudioActive,true);});}catch(e){}
  try{document.addEventListener('ended',function(e){var t=e&&e.target;if(t&&!t.isConnected&&__mediaSet.has(t))__mediaSet.delete(t);__reportAudioActive();},true);}catch(e){}
  try{document.addEventListener('loadedmetadata',function(e){var t=e&&e.target;if(t&&t.tagName==='VIDEO'){__hasVideo=true;__reportContentAspect();__applyPositionVars();}},true);}catch(e){}
  try{
    var __natCreateEl=Document&&Document.prototype&&Document.prototype.createElement;
    if(typeof __natCreateEl==='function'){
      Document.prototype.createElement=function(tag){
        var el=__natCreateEl.apply(this,arguments);
        if(typeof tag==='string'){var lt=tag.toLowerCase();if(lt==='audio'||lt==='video')__syncMediaEl(el);}
        return el;
      };
    }
    var __natCreateElNs=Document&&Document.prototype&&Document.prototype.createElementNS;
    if(typeof __natCreateElNs==='function'){
      Document.prototype.createElementNS=function(ns,tag){
        var el=__natCreateElNs.apply(this,arguments);
        if(typeof tag==='string'){var lt=tag.toLowerCase();if(lt==='audio'||lt==='video')__syncMediaEl(el);}
        return el;
      };
    }
  }catch(e){}
  try{
    var __streamPort=null;
    window.addEventListener('message',function(e){
      if(!e||e.data!=='__mirage_port'||!e.ports||!e.ports[0])return;
      if(e.origin&&e.origin!=='null'&&window.location&&e.origin!==window.location.origin)return;
      if(__streamPort){try{__streamPort.close();}catch(ex){}}
      var port=e.ports[0];
      __streamPort=port;
      port.onmessage=function(ev){
        var raw=ev&&ev.data;if(typeof raw!=='string'||!raw)return;
        var lines=raw.split('\n');
        for(var li=0;li<lines.length;li++){
          var line=lines[li];if(line.length<3||line.charCodeAt(1)!==58)continue;
          var tag=line.charCodeAt(0),body=line.slice(2);
          if(tag===86){var vp=body.split(',');if(vp.length>=3&&window.__mirageSetViewport)window.__mirageSetViewport(Number(vp[0]),Number(vp[1]),Number(vp[2]));}
          else if(tag===77){var mp=body.split(',');if(mp.length>=2&&window.__mirageDispatchNormalized)window.__mirageDispatchNormalized(2,Number(mp[0]),Number(mp[1]));}
          else if(tag===83&&__audioListeners.length&&!__paused){var sp=body.split(',');if(sp.length>=128){var arr=new Array(128);for(var si=0;si<128;si++)arr[si]=Number(sp[si])||0;window.__miragePushAudioSpectrum(arr);}}
        }
      };
      try{if(typeof port.start==='function')port.start();}catch(ex){}
      try{port.postMessage('ok');}catch(ex){}
    });
  }catch(e){}
  var __ctxs=new Set(),__ctxGain=new WeakMap(),__ctxDest=new WeakMap(),__ctxOps=new WeakMap(),__ctxWantRun=new WeakMap(),__lastAudioActive=null,__lastAudioCount=-1;
  function __isMediaAudible(el){
    if(!el||el.paused||el.ended||el.__wrMutedPause)return false;
    var m=__mediaMuted.has(el)?!!__mediaMuted.get(el):__readMuted(el);
    if(m)return false;
    var v=__mediaVol.has(el)?__mediaVol.get(el):__readVol(el);
    return !(typeof v==='number'&&v<=0);
  }
  function __reportAudioActive(){
    var count=0;
    var list=__allMedia();
    for(var i=0;i<list.length;i++){if(__isMediaAudible(list[i])){count++;}}
    __ctxs.forEach(function(ctx){
      if(ctx&&ctx.state==='running'&&__ctxWantRun.get(ctx)!==false)count++;
    });
    var active=count>0;
    if(count!==__lastAudioCount){
      __lastAudioCount=count;
      try{if(window.__mirageAudioHost&&typeof window.__mirageAudioHost.setAudioStreamCount==='function')window.__mirageAudioHost.setAudioStreamCount(count);}catch(e){}
    }
    if(active!==__lastAudioActive){
      __lastAudioActive=active;
      try{if(window.__mirageAudioHost&&typeof window.__mirageAudioHost.setAudioActive==='function')window.__mirageAudioHost.setAudioActive(active);}catch(e){}
    }
  }
  function __ignore(p){try{if(p&&p.catch)p.catch(function(){});}catch(e){}}
  function __ensureGain(ctx){
    if(!ctx||(window.OfflineAudioContext&&(ctx instanceof OfflineAudioContext)))return null;
    var g=__ctxGain.get(ctx);
    if(!g&&typeof ctx.createGain==='function'){
      try{
        var dest=ctx.destination;
        g=ctx.createGain();
        __ctxInternal.add(g);
        g.gain.value=__blocked()?0:__vol;
        __ctxDest.set(ctx,dest);__ctxGain.set(ctx,g);
        if(__bakeAudio){
          var silentSink=ctx.createGain();
          __ctxInternal.add(silentSink);
          silentSink.gain.value=0;
          if(__natConnect)__natConnect.call(silentSink,dest);
          var capOk=false;
          if(typeof ctx.createScriptProcessor==='function'){
            try{
              var proc=ctx.createScriptProcessor(4096,2,2);
              __ctxInternal.add(proc);
              var u8=new Uint8Array(4096*4);
              var ctxId=__bakeCtxSeq++;
              proc.onaudioprocess=function(ev){
                try{
                  var inBuf=ev&&ev.inputBuffer;if(!inBuf)return;
                  var n=inBuf.length|0;if(n<=0)return;
                  var ch0=inBuf.getChannelData(0);
                  var ch1=(inBuf.numberOfChannels>1)?inBuf.getChannelData(1):ch0;
                  if(!__bakeCapOn){
                    if(!__bakeNonSilentSeen){
                      for(var s=0;s<n;s++){if(Math.abs(ch0[s])>1e-5||Math.abs(ch1[s])>1e-5){__bakeNonSilentSeen=true;break;}}
                    }
                    return;
                  }
                  var need=n*4;
                  if(u8.length<need)u8=new Uint8Array(need);
                  var nz=__bakeNonSilentSeen;
                  for(var i=0,o=0;i<n;i++,o+=4){
                    var sl=ch0[i],sr=ch1[i];
                    var il=(sl===sl)?((sl>=1)?32767:((sl<=-1)?-32768:((sl<0?(sl*32768):(sl*32767))|0))):0;
                    var ir=(sr===sr)?((sr>=1)?32767:((sr<=-1)?-32768:((sr<0?(sr*32768):(sr*32767))|0))):0;
                    if(il!==0||ir!==0)nz=true;
                    u8[o]=il&255;u8[o+1]=(il>>8)&255;
                    u8[o+2]=ir&255;u8[o+3]=(ir>>8)&255;
                  }
                  if(nz&&!__bakeNonSilentSeen)__bakeNonSilentSeen=true;
                  var bin='';
                  for(var off=0;off<need;off+=4096){var end=off+4096;if(end>need)end=need;bin+=String.fromCharCode.apply(null,u8.subarray(off,end));}
                  var b64=btoa(bin);
                  if(window.__mirageAudioHost&&typeof window.__mirageAudioHost.onBakeAudioPcm==='function'){
                    window.__mirageAudioHost.onBakeAudioPcm(ctxId,Math.round(ctx.sampleRate||48000),b64);
                  }
                }catch(e){}
              };
              if(__natConnect){__natConnect.call(g,proc);__natConnect.call(proc,silentSink);}
              __ctxCap.set(ctx,{id:ctxId,proc:proc,sink:silentSink,u8:u8});
              __bakeCapNodes.push(proc,silentSink);
              capOk=true;
            }catch(e){}
          }
          if(!capOk){if(__natConnect)__natConnect.call(g,silentSink);__bakeCapNodes.push(silentSink);}
        }else{
          if(__natConnect)__natConnect.call(g,dest);
          if(!__blocked()&&ctx.state==='suspended'&&__ctxWantRun.get(ctx)!==false){var _ops=__ctxOps.get(ctx);if(_ops&&typeof _ops.resume==='function')__ignore(_ops.resume.call(ctx));else if(typeof ctx.resume==='function')__ignore(ctx.resume());}
        }
      }catch(e){}
    }
    return g;
  }
  var __natConnect=window.AudioNode&&AudioNode.prototype&&AudioNode.prototype.connect;
  var __natDisconnect=window.AudioNode&&AudioNode.prototype&&AudioNode.prototype.disconnect;
  if(__natConnect){
    try{AudioNode.prototype.connect=function(dest){if(dest&&this.context&&dest===this.context.destination&&!__ctxInternal.has(this)){var g=__ensureGain(this.context);if(g&&this!==g){__ctxHasSource.set(this.context,true);var args=Array.prototype.slice.call(arguments);args[0]=g;return __natConnect.apply(this,args);}}return __natConnect.apply(this,arguments);};}catch(e){}
  }
  if(__natDisconnect){
    try{AudioNode.prototype.disconnect=function(dest){if(dest&&this.context&&dest===this.context.destination&&!__ctxInternal.has(this)){var g=__ctxGain.get(this.context);if(g&&this!==g){var args=Array.prototype.slice.call(arguments);args[0]=g;return __natDisconnect.apply(this,args);}}return __natDisconnect.apply(this,arguments);};}catch(e){}
  }
  function __trackCtx(ctx,ops){
    if(!ctx||!ops)return ctx;
    if(!__ctxWantRun.has(ctx))__ctxWantRun.set(ctx,true);
    if(!__ctxs.has(ctx)&&typeof ctx.addEventListener==='function'){try{ctx.addEventListener('statechange',__reportAudioActive);}catch(e){}}
    __ctxs.add(ctx);__ctxOps.set(ctx,ops);__ensureGain(ctx);
    if(__blocked()&&ctx.state!=='closed'){if(ctx.state==='running')__ctxWantRun.set(ctx,true);__ignore(ops.suspend.call(ctx));}
    else if(!__blocked()&&ctx.state==='suspended'){__ignore(ops.resume.call(ctx));}
    __reportAudioActive();
    return ctx;
  }
  function __patchCtx(name){
    var Nat=window[name];if(typeof Nat!=='function'||!Nat.prototype)return;
    var pr=Nat.prototype;
    if(pr.__mirageCtxPatched){window[name]=pr.__mirageCtxCtor;return;}
    var ops={resume:pr.resume,suspend:pr.suspend,close:pr.close,createMediaSrc:pr.createMediaElementSource,decode:pr.decodeAudioData};
    if(typeof ops.resume!=='function'||typeof ops.suspend!=='function')return;
    pr.__mirageCtxPatched=true;
    pr.resume=function(){__trackCtx(this,ops);__ctxWantRun.set(this,true);if(__blocked()){__ignore(ops.suspend.call(this));__reportAudioActive();return Promise.resolve();}var p=ops.resume.apply(this,arguments);if(p&&typeof p.then==='function'){p.then(__reportAudioActive,__reportAudioActive);}else{__reportAudioActive();}return p;};
    pr.suspend=function(){__trackCtx(this,ops);__ctxWantRun.set(this,false);var p=ops.suspend.apply(this,arguments);if(p&&typeof p.then==='function'){p.then(__reportAudioActive,__reportAudioActive);}else{__reportAudioActive();}return p;};
    if(typeof ops.close==='function'){pr.close=function(){__ctxs.delete(this);__ctxWantRun.set(this,false);var p=ops.close.apply(this,arguments);__reportAudioActive();return p;};}
    if(typeof ops.decode==='function'){pr.decodeAudioData=function(){__ctxHasSource.set(this,true);return ops.decode.apply(this,arguments);};}
    if(__bakeAudio&&typeof ops.createMediaSrc==='function'){
      pr.createMediaElementSource=function(el){
        if(el&&__elBakeAttached.has(el)){if(this===__bakeMediaCtx&&el.__mirageBakeSrc)return el.__mirageBakeSrc;return this.createGain();}
        var node=ops.createMediaSrc.apply(this,arguments);
        if(el){__elPageOwned.add(el);__ctxHasSource.set(this,true);}
        return node;
      };
    }
    var Wrapped=function(o){var c=arguments.length?new Nat(o):new Nat();return __trackCtx(c,ops);};
    Wrapped.prototype=pr;try{Object.setPrototypeOf(Wrapped,Nat);}catch(e){}
    pr.__mirageCtxCtor=Wrapped;
    window[name]=Wrapped;
  }
  __patchCtx('AudioContext');__patchCtx('webkitAudioContext');
  function __ensureBakeMediaCtx(){
    if(!__bakeAudio)return null;
    if(__bakeMediaCtx&&__bakeMediaCtx.state!=='closed')return __bakeMediaCtx;
    var Ctor=window.AudioContext||window.webkitAudioContext;
    if(typeof Ctor!=='function')return null;
    try{
      __bakeMediaCtx=new Ctor();
      __ensureGain(__bakeMediaCtx);
      var ops=__ctxOps.get(__bakeMediaCtx);
      if(ops&&!__blocked()&&__bakeMediaCtx.state==='suspended')__ignore(ops.resume.call(__bakeMediaCtx));
      return __bakeMediaCtx;
    }catch(e){return null;}
  }
  function __ensureMediaBakeAttached(el){
    if(!__bakeAudio||!el||__elPageOwned.has(el)||__elBakeAttached.has(el))return false;
    var ctx=__ensureBakeMediaCtx();if(!ctx)return false;
    var ops=__ctxOps.get(ctx);var natCreate=ops&&ops.createMediaSrc;
    if(typeof natCreate!=='function')return false;
    var g=__ensureGain(ctx);if(!g)return false;
    try{
      var src=natCreate.call(ctx,el);
      if(__natConnect)__natConnect.call(src,g);
      __elBakeAttached.add(el);
      el.__mirageBakeSrc=src;
      __bakeCapNodes.push(src);
      return true;
    }catch(e){return false;}
  }
  function __applyAudio(){
    try{document.querySelectorAll('audio,video').forEach(__syncMediaEl);}catch(e){}
    __mediaSet.forEach(function(el){if(!el||(!el.isConnected&&el.paused&&el.ended&&__streams.indexOf(el)<0&&!el.__wrWasPlay&&!el.__wrMutedPause&&!el.__wrPlayReq)){__mediaSet.delete(el);return;}__syncMediaEl(el);});
    var b=__blocked();
    if(!b){__allMedia().forEach(function(s){try{if(s&&s.paused&&!s.ended&&(s.__wrMutedPause||s.autoplay||s.__wrPlayReq)){s.__wrMutedPause=false;__ignore(__bakeAudio?s.play():(__natPlay?__natPlay.call(s):s.play()));}}catch(e){}});}
    __ctxs.forEach(function(ctx){
      if(!ctx||ctx.state==='closed'){__ctxs.delete(ctx);return;}
      var g=__ctxGain.get(ctx);if(g)try{g.gain.value=b?0:__vol;}catch(e){}
      var ops=__ctxOps.get(ctx);if(!ops)return;
      if(b){if(ctx.state==='running')__ctxWantRun.set(ctx,true);__ignore(ops.suspend.call(ctx));}
      else if(__ctxWantRun.get(ctx))__ignore(ops.resume.call(ctx));
    });
    __reportAudioActive();
  }
  window.wallpaperRegisterAudioStream=function(el){if(el&&__streams.indexOf(el)<0)__streams.push(el);__syncMediaEl(el);return el;};
  window.wallpaperRemoveAudioStream=function(el){var i=__streams.indexOf(el);if(i>=0)__streams.splice(i,1);};
  var __audioListeners=[];
  function __notifyAudioListenerCount(){try{if(window.__mirageAudioHost&&typeof window.__mirageAudioHost.setAudioListenerCount==='function')window.__mirageAudioHost.setAudioListenerCount(__audioListeners.length);}catch(e){}}
  window.wallpaperRegisterAudioListener=function(cb){if(typeof cb==='function'&&__audioListeners.indexOf(cb)<0){__audioListeners.push(cb);__notifyAudioListenerCount();}};
  window.wallpaperRemoveAudioListener=function(cb){var i=__audioListeners.indexOf(cb);if(i>=0){__audioListeners.splice(i,1);__notifyAudioListenerCount();}};
  window.__miragePushAudioSpectrum=function(a){if(__paused||!__audioListeners.length||!a)return;for(var i=0;i<__audioListeners.length;i++){try{__audioListeners[i](a);}catch(e){}}};
  window.wallpaperRequestRandomFileForProperty=function(){};
  var __pendingProps={},__pendingGeneral=null,__listener=null,__flushScheduled=false;
  var __natSetTimeout=window.setTimeout.bind(window),__natClearTimeout=window.clearTimeout.bind(window);
  function __flushProps(){
    __flushScheduled=false;
    var l=__listener;if(!l)return;
    if(__pendingGeneral&&typeof l.applyGeneralProperties==='function'){try{var g=__pendingGeneral;__pendingGeneral=null;l.applyGeneralProperties(g);}catch(e){console.error('Mirage applyGeneralProperties:',e);}}
    if(Object.keys(__pendingProps).length&&typeof l.applyUserProperties==='function'){try{var p=__pendingProps;__pendingProps={};l.applyUserProperties(p);}catch(e){console.error('Mirage applyUserProperties:',e);}__schedStageChecks([50,250,600],false);}
  }
  function __scheduleFlush(){
    if(!__listener||__flushScheduled)return;
    __flushScheduled=true;
    __natSetTimeout(__flushProps,0);
  }
  try{Object.defineProperty(window,'wallpaperPropertyListener',{configurable:true,enumerable:true,get:function(){return __listener;},set:function(v){__listener=v;__scheduleFlush();}});}catch(e){__listener=window.wallpaperPropertyListener||null;}
  window.__mirageApplyProps=function(p){if(!p||typeof p!=='object')return;Object.keys(p).forEach(function(k){__pendingProps[k]=p[k];});__flushProps();};
  window.__mirageApplyGeneral=function(g){if(!g||typeof g!=='object')return;__pendingGeneral=g;__flushProps();};
  if(!__bakeMode&&window.HTMLCanvasElement&&HTMLCanvasElement.prototype&&typeof HTMLCanvasElement.prototype.getContext==='function'){
    try{
      var __natGetCtx=HTMLCanvasElement.prototype.getContext;
      HTMLCanvasElement.prototype.getContext=function(type,attrs){
        if(type==='webgl'||type==='experimental-webgl'||type==='webgl2'){
          var next=attrs&&typeof attrs==='object'?Object.assign({},attrs):{};
          next.antialias=false;
          if(!next.powerPreference)next.powerPreference='low-power';
          return __natGetCtx.call(this,type,next);
        }
        return __natGetCtx.apply(this,arguments);
      };
    }catch(e){}
  }
  function __patchWebGLTextureClamp(Ctor){
    if(!Ctor||!Ctor.prototype||!Ctor.prototype.texImage2D||!Ctor.prototype.getParameter)return;
    var natTex=Ctor.prototype.texImage2D,natParam=Ctor.prototype.getParameter;
    Ctor.prototype.texImage2D=function(){
      var scratch=null;
      if(arguments[1]===0&&(arguments.length===6||arguments.length>=9)){
        var idx=(arguments.length===6)?5:8;
        var src=arguments[idx];
        if(src&&typeof src==='object'&&!(src instanceof ArrayBuffer)&&!ArrayBuffer.isView(src)&&!(window.ImageData&&src instanceof ImageData)){
          var w=(src.naturalWidth||src.videoWidth||src.width)|0;
          var h=(src.naturalHeight||src.videoHeight||src.height)|0;
          var maxTex=this.__mirageMaxTex||(this.__mirageMaxTex=Math.min(4096,natParam.call(this,this.MAX_TEXTURE_SIZE)||4096));
          if(w>0&&h>0&&(w>maxTex||h>maxTex)){
            var scale=Math.min(maxTex/w,maxTex/h);
            var tw=Math.max(1,Math.floor(w*scale)),th=Math.max(1,Math.floor(h*scale));
            scratch=document.createElement('canvas');scratch.width=tw;scratch.height=th;
            var ctx=scratch.getContext('2d');
            if(ctx){ctx.drawImage(src,0,0,tw,th);arguments[idx]=scratch;if(idx===8){arguments[3]=tw;arguments[4]=th;}}
          }
        }
      }
      try{return natTex.apply(this,arguments);}finally{if(scratch){scratch.width=0;scratch.height=0;}}
    };
  }
  __patchWebGLTextureClamp(window.WebGLRenderingContext);
  __patchWebGLTextureClamp(window.WebGL2RenderingContext);
  var __webglLostTimer=0;
  try{
    window.addEventListener('webglcontextlost',function(){
      if(__webglLostTimer)return;
      __webglLostTimer=__natSetTimeout(function(){
        __webglLostTimer=0;
        try{if(window.__mirageAudioHost&&typeof window.__mirageAudioHost.onWebGlContextLost==='function')window.__mirageAudioHost.onWebGlContextLost();}catch(e){}
      },2500);
    },true);
    window.addEventListener('webglcontextrestored',function(){if(__webglLostTimer){__natClearTimeout(__webglLostTimer);__webglLostTimer=0;}},true);
  }catch(e){}
  window.__mirageSetAudio=function(m,v){__muted=!!m;if(typeof v==='number'&&isFinite(v))__vol=Math.max(0,Math.min(1,v));__applyAudio();};
  var __rafSerial=1,__rafQ={},__rafCount=0,__rafCancelled={},__rafNat=0,__rafTimer=0,__nextRaf=0;
  var __natRaf=(window.requestAnimationFrame||function(cb){return setTimeout(function(){cb(performance.now());},16);}).bind(window);
  var __natCancel=(window.cancelAnimationFrame||clearTimeout).bind(window);
  var __natSetInterval=window.setInterval.bind(window),__natClearInterval=window.clearInterval.bind(window);
  function __cancelRafSched(){if(__rafNat){__natCancel(__rafNat);__rafNat=0;}if(__rafTimer){__natClearTimeout(__rafTimer);__rafTimer=0;}}
  function __runRaf(ts){
    __rafNat=0;if(__paused)return;
    var effFps=(__bakeAudioThrottle&&!__bakeStepped)?__bakeAudioThrottleFps:__rafFps;
    var iv=(effFps>0&&effFps<238)?(1000/effFps):0;
    var tol=(effFps<=60)?(iv*0.25):(iv*0.2);
    if(iv&&__nextRaf&&(__nextRaf-ts)>(iv*2))__nextRaf=0;
    if(iv&&__nextRaf&&ts<(__nextRaf-tol)){
      var rem=__nextRaf-ts;
      if(iv>=28&&rem>16&&!__bakeMode){
        __rafTimer=__natSetTimeout(function(){__rafTimer=0;__schedRaf();},Math.max(1,Math.floor(rem-10)));
      }else{
        __schedRaf();
      }
      return;
    }
    if(iv){if(!__nextRaf||(ts-__nextRaf)>iv)__nextRaf=ts+iv;else __nextRaf+=iv;}else{__nextRaf=0;}
    var q=__rafQ;__rafQ={};__rafCount=0;__rafCancelled={};
    for(var id in q){if(!Object.prototype.hasOwnProperty.call(q,id)||__rafCancelled[id])continue;try{q[id](ts);}catch(e){__natSetTimeout(function(){throw e;},0);}}
  }
  function __schedRaf(){
    if(__paused||__bakeStepped||__rafNat||__rafTimer||__rafCount<=0)return;
    __rafNat=__natRaf(__runRaf);
  }
  window.requestAnimationFrame=function(cb){var id=__rafSerial++;__rafQ[id]=cb;__rafCount++;__schedRaf();return id;};
  window.cancelAnimationFrame=function(id){if(Object.prototype.hasOwnProperty.call(__rafQ,id)){delete __rafQ[id];if(__rafCount>0)__rafCount--;}__rafCancelled[id]=1;};
  window.__mirageSetFps=function(fps){__fps=__bakeMode?0:((isFinite(fps)&&fps>0&&fps<=240)?fps:0);__rafFps=__fps;__nextRaf=0;if(__rafTimer){__natClearTimeout(__rafTimer);__rafTimer=0;__schedRaf();}};
  window.__mirageSetRafFps=function(fps){__rafFps=__bakeMode?0:((isFinite(fps)&&fps>0&&fps<=240)?fps:0);__nextRaf=0;if(__rafTimer){__natClearTimeout(__rafTimer);__rafTimer=0;__schedRaf();}};
  var __tSerial=100000000,__timers={};
  function __nowMs(){return __bakeStepped?__vPerfNow:__natPerfNow();}
  function __schedTimer(id){
    var t=__timers[id];if(!t||__paused||t.nat)return;
    t.due=__nowMs()+t.rem;
    if(__bakeStepped)return;
    t.nat=__natSetTimeout(function(){var cur=__timers[id];if(!cur)return;cur.nat=0;if(__paused){cur.rem=Math.max(0,cur.due-__nowMs());return;}if(!cur.rep)delete __timers[id];try{cur.fn.apply(window,cur.args);}catch(e){__natSetTimeout(function(){throw e;},0);}if(cur.rep&&__timers[id]){cur.rem=cur.delay;__schedTimer(id);}},t.rem);
  }
  function __mkTimer(fn,delay,rep,args){
    if(typeof fn!=='function')return rep?__natSetInterval(fn,delay):__natSetTimeout(fn,delay);
    var id=__tSerial++,n=Number(delay),ms=(isFinite(n)&&n>0)?Math.min(2147483647,n):0;
    __timers[id]={fn:fn,args:args,delay:ms,rem:ms,rep:rep,nat:0,due:0};__schedTimer(id);return id;
  }
  window.setTimeout=function(fn,d){return __mkTimer(fn,d,false,Array.prototype.slice.call(arguments,2));};
  window.setInterval=function(fn,d){return __mkTimer(fn,d,true,Array.prototype.slice.call(arguments,2));};
  window.clearTimeout=window.clearInterval=function(id){var t=__timers[id];if(t){if(t.nat)__natClearTimeout(t.nat);delete __timers[id];return;}__natClearTimeout(id);__natClearInterval(id);};
  var __hidden=__paused;
  function __ensurePauseClass(p){
    var root=document.documentElement;if(!root)return;
    if(p&&!document.getElementById('__mirage_pause_style')){var st=document.createElement('style');st.id='__mirage_pause_style';st.textContent='html.__mirage-paused *,html.__mirage-paused *::before,html.__mirage-paused *::after{-webkit-animation-play-state:paused!important;animation-play-state:paused!important;}';(document.head||root).appendChild(st);}
    if(p)root.classList.add('__mirage-paused');else root.classList.remove('__mirage-paused');
  }
  if(__paused)__ensurePauseClass(true);
  try{Object.defineProperty(document,'hidden',{configurable:true,get:function(){return __hidden;}});Object.defineProperty(document,'visibilityState',{configurable:true,get:function(){return __hidden?'hidden':'visible';}});}catch(e){}
  function __allMedia(){var s=new Set(),a=[];__streams.forEach(function(m){if(m&&!s.has(m)){s.add(m);a.push(m);}});try{document.querySelectorAll('audio,video').forEach(function(m){if(m&&!s.has(m)){s.add(m);a.push(m);}});}catch(e){}try{__mediaSet.forEach(function(m){if(m&&!s.has(m)){s.add(m);a.push(m);}});}catch(e){}return a;}
  var __stageActive=false,__stageW=0,__stageH=0,__stageVw=0,__stageVh=0,__stageTimers=[],__inFillResize=false;
  var __stageSkipTags={SCRIPT:1,STYLE:1,LINK:1,META:1,AUDIO:1,VIDEO:1,NOSCRIPT:1,TEMPLATE:1};
  function __clearStageTimers(){
    for(var i=0;i<__stageTimers.length;i++){try{__natClearTimeout(__stageTimers[i]);}catch(e){}}
    __stageTimers=[];
  }
  function __clearStageStyle(){
    var wasActive=__stageActive;
    __stageActive=false;
    var el=document.getElementById('__mirage_stage_style');
    if(el)el.textContent='';
    if(document.body&&document.body.style){try{document.body.style.removeProperty('transform');document.body.style.removeProperty('transform-origin');document.body.style.removeProperty('will-change');}catch(e){}}
    __previewTf=false;
    if(wasActive){__reportContentAspect();if(__zoom>1.001)__applyPositionVars();}
  }
  function __vpW(){var d=document.documentElement;return (d&&d.clientWidth)||window.innerWidth||0;}
  function __vpH(){var d=document.documentElement;return (d&&d.clientHeight)||window.innerHeight||0;}
  function __computeStageTransform(){
    var vw=__vpW(),vh=__vpH();
    var sx,sy,s;
    if(__fill===0){sx=vw/__stageW;sy=vh/__stageH;}
    else if(__fill===1){s=Math.min(vw/__stageW,vh/__stageH);sx=s;sy=s;}
    else{s=Math.max(vw/__stageW,vh/__stageH);sx=s;sy=s;}
    sx*=__zoom;sy*=__zoom;
    var swScaled=__stageW*sx,shScaled=__stageH*sy;
    var ox=(swScaled>vw+0.5)?(0.5-__posX)*(swScaled-vw):0;
    var oy=(shScaled>vh+0.5)?(0.5-__posY)*(shScaled-vh):0;
    var panPart=(Math.abs(ox)<0.5&&Math.abs(oy)<0.5)?'':' translate3d('+ox.toFixed(1)+'px,'+oy.toFixed(1)+'px,0)';
    var scalePart=(Math.abs(sx-1)<0.001&&Math.abs(sy-1)<0.001)?'':' scale('+sx.toFixed(5)+','+sy.toFixed(5)+')';
    return 'translate3d(-50%,-50%,0)'+panPart+scalePart;
  }
  function __applyPositionVars(){
    if(__stageActive||__hasVideo){
      var root=document.documentElement;
      if(root&&root.style){
        var vx=(__stageActive||__fill===2)?__posX:0.5;
        var vy=(__stageActive||__fill===2)?__posY:0.5;
        root.style.setProperty('--mirage-pos-x',(vx*100).toFixed(2)+'%');
        root.style.setProperty('--mirage-pos-y',(vy*100).toFixed(2)+'%');
      }
    }
    if(__stageActive&&document.body&&document.body.style){
      __previewTf=false;
      document.body.style.setProperty('will-change','transform','important');
      document.body.style.setProperty('transform',__computeStageTransform(),'important');
    }else if(document.body&&document.body.style){
      var vw=__vpW(),vh=__vpH();
      if(__zoom>1.001&&vw>0&&vh>0){
        var bx=1,by=1;
        if(__hasVideo&&__fill===1){
          var va=__videoNaturalAspect(),sa=vw/vh;
          if(va>0){if(va>sa)by=sa/va;else bx=va/sa;}
        }
        var ox=Math.max(0,bx*__zoom-1)*(0.5-__posX)*vw;
        var oy=Math.max(0,by*__zoom-1)*(0.5-__posY)*vh;
        document.body.style.setProperty('will-change','transform','important');
        document.body.style.setProperty('transform-origin','center center','important');
        document.body.style.setProperty('transform','translate3d('+ox.toFixed(2)+'px,'+oy.toFixed(2)+'px,0) scale('+__zoom.toFixed(5)+')','important');
        __previewTf=true;
      }else if(__previewTf){
        document.body.style.removeProperty('transform');
        document.body.style.removeProperty('transform-origin');
        document.body.style.removeProperty('will-change');
        __previewTf=false;
      }
    }
  }
  function __applyStageStyle(){
    var vw=window.innerWidth||0,vh=window.innerHeight||0;
    if(!__stageActive||!__stageW||!__stageH||vw<=0||vh<=0){__clearStageStyle();return;}
    var root=document.head||document.documentElement;if(!root)return;
    var tf=__computeStageTransform();
    var el=document.getElementById('__mirage_stage_style');
    if(!el){el=document.createElement('style');el.id='__mirage_stage_style';root.appendChild(el);}
    el.textContent='html{background-color:#000!important;width:100%!important;height:100%!important;overflow:hidden!important;}body{position:fixed!important;left:50%!important;top:50%!important;right:auto!important;bottom:auto!important;width:'+Math.round(__stageW)+'px!important;height:'+Math.round(__stageH)+'px!important;margin:0!important;overflow:hidden!important;background-attachment:scroll!important;transform-origin:center center!important;transform:'+tf+'!important;}';
    __reportContentAspect();
    __applyPositionVars();
  }
  function __syncDesktopStage(forceReset){
    var vw=window.innerWidth||0,vh=window.innerHeight||0;
    if(!document.body||vw<=0||vh<=0){__clearStageStyle();return;}
    if(forceReset||(__stageActive&&(Math.abs(vw-__stageVw)>2||Math.abs(vh-__stageVh)>2))){__clearStageStyle();}
    if(__stageActive){__applyStageStyle();return;}
    var nodes;try{nodes=document.querySelectorAll('body > *, canvas');}catch(e){return;}
    var maxDim=Math.max(vw,vh),found=false,maxRight=0,maxBottom=0;
    for(var i=0;i<nodes.length;i++){
      var el=nodes[i];if(!el)continue;
      var tag=(el.tagName||'').toUpperCase();if(__stageSkipTags[tag])continue;
      var cs=null;try{cs=window.getComputedStyle(el);}catch(e){}
      if(cs&&(cs.display==='none'||cs.visibility==='hidden'||(cs.opacity!==''&&Number(cs.opacity)===0)))continue;
      var r;try{r=el.getBoundingClientRect();}catch(e){continue;}
      if(!r||r.width<32||r.height<vh*0.2||r.left>maxDim*3||r.width>maxDim*4)continue;
      var cx=(r.left+r.right)*0.5,cy=(r.top+r.bottom)*0.5;
      if((r.right>vw*1.15&&cx>vw*0.65)||(r.bottom>vh*1.15&&cy>vh*0.65)){
        found=true;
        if(r.right>maxRight)maxRight=r.right;
        if(r.bottom>maxBottom)maxBottom=r.bottom;
      }
    }
    if(!found)return;
    var sw,sh;
    if(maxBottom>vh*1.08){sw=(vw<vh)?Math.max(maxBottom*16/9,maxRight):Math.max(vw,maxRight);sh=maxBottom;}
    else{sw=Math.max(vh*16/9,maxRight);sh=vh;}
    sw=Math.min(sw,vw*8);sh=Math.min(sh,vh*8);
    __stageActive=true;__stageW=sw;__stageH=sh;__stageVw=vw;__stageVh=vh;
    __applyStageStyle();
  }
  function __schedStageChecks(delays,forceFirst){
    if(forceFirst)__clearStageTimers();
    for(var i=0;i<delays.length;i++){
      (function(d,f){__stageTimers.push(__natSetTimeout(function(){if(!__paused)__syncDesktopStage(f);},d));})(delays[i],forceFirst&&i===0);
    }
  }
  function __updateFillCss(){
    var fit=(__fill===0)?'fill':(__fill===1?'contain':'cover');
    var root=document.head||document.documentElement;if(!root)return;
    var el=document.getElementById('__mirage_fill_style');
    if(!el){el=document.createElement('style');el.id='__mirage_fill_style';root.appendChild(el);}
    el.textContent='html,body{margin:0;padding:0;width:100%;height:100%;overflow:hidden;}video{object-fit:'+fit+'!important;object-position:var(--mirage-pos-x,50%) var(--mirage-pos-y,50%)!important;}';
  }
  window.__mirageSetFillMode=function(mode){
    if(mode===__fill&&document.getElementById('__mirage_fill_style'))return;
    __fill=mode;
    __updateFillCss();
    __applyPositionVars();
    if(__stageActive){__applyStageStyle();}
    __inFillResize=true;
    try{window.dispatchEvent(new Event('resize'));}catch(e){}finally{__inFillResize=false;}
  };
  window.__mirageSetPosition=function(x,y){
    __posX=(typeof x==='number'&&isFinite(x))?Math.max(0,Math.min(1,x)):0.5;
    __posY=(typeof y==='number'&&isFinite(y))?Math.max(0,Math.min(1,y)):0.5;
    __applyPositionVars();
  };
  window.__mirageSetViewport=function(z,x,y){
    __zoom=(typeof z==='number'&&isFinite(z))?Math.max(1,Math.min(16,z)):1;
    __posX=(typeof x==='number'&&isFinite(x))?Math.max(0,Math.min(1,x)):0.5;
    __posY=(typeof y==='number'&&isFinite(y))?Math.max(0,Math.min(1,y)):0.5;
    __applyPositionVars();
  };
  if(document.documentElement)window.__mirageSetFillMode(__fill);
  document.addEventListener('DOMContentLoaded',function(){try{document.querySelectorAll('audio,video').forEach(__syncMediaEl);}catch(e){}if(!__hasVideo&&document.querySelector('video'))__hasVideo=true;if(__hasVideo)__reportContentAspect();__ensurePauseClass(__paused);window.__mirageSetFillMode(__fill);__applyAudio();__schedStageChecks([0,200],false);},{once:true});
  window.addEventListener('load',function(){try{document.querySelectorAll('audio,video').forEach(__syncMediaEl);}catch(e){}__schedStageChecks([0,250,1000],false);});
  window.addEventListener('resize',function(){if(!__inFillResize)__schedStageChecks([0,200],true);});
  var __pausedAnims=new WeakSet();
  window.__mirageSetPaused=function(p){
    p=!!p;if(__paused===p)return;__paused=p;window.wallpaperEngine_paused=p;__nextRaf=0;
    __ensurePauseClass(p);
    __hidden=p;
    if(!p){
      __schedRaf();
      Object.keys(__timers).forEach(function(id){__schedTimer(id);});
      if(!__bakeMode&&typeof document.getAnimations==='function'){try{document.getAnimations().forEach(function(a){if(__pausedAnims.has(a)){__pausedAnims.delete(a);try{a.play();}catch(ex){}}});}catch(e){}}
      __allMedia().forEach(function(s){try{if((s.__wrWasPlay||s.__wrPlayReq)&&!s.ended){s.__wrWasPlay=false;s.__wrHostPause=false;var pr=s.play();if(pr&&pr.catch)pr.catch(function(){});}}catch(e){}});
    }
    try{document.dispatchEvent(new Event('visibilitychange'));}catch(e){}
    if(p){
      __cancelRafSched();
      Object.keys(__timers).forEach(function(id){var t=__timers[id];if(t.nat){__natClearTimeout(t.nat);t.nat=0;t.rem=Math.max(0,t.due-__nowMs());}});
      if(!__bakeMode&&typeof document.getAnimations==='function'){try{document.getAnimations().forEach(function(a){if(a.playState==='running'){__pausedAnims.add(a);try{a.pause();}catch(ex){}}});}catch(e){}}
      __allMedia().forEach(function(s){try{s.__wrWasPlay=!s.paused;s.__wrHostPause=true;if(s.__wrWasPlay)s.pause();s.__wrHostPause=false;}catch(e){}});
    }
    __applyAudio();
    try{if(__listener&&typeof __listener.setPaused==='function')__listener.setPaused(p);}catch(e){}
  };
  window.__mirageDispatchNormalized=function(action,x01,y01){
    try{
      var x=Math.max(0,Math.min(1,Number(x01)||0))*(window.innerWidth||1);
      var y=Math.max(0,Math.min(1,Number(y01)||0))*(window.innerHeight||1);
      var target=document.elementFromPoint(x,y)||document.body||document.documentElement;if(!target)return;
      var type=(action===0)?'mousedown':((action===1||action===3)?'mouseup':'mousemove');
      var btns=(action===0||action===2)?1:0;
      target.dispatchEvent(new MouseEvent(type,{bubbles:true,cancelable:true,view:window,clientX:x,clientY:y,button:0,buttons:btns}));
      if(action===1){target.dispatchEvent(new MouseEvent('click',{bubbles:true,cancelable:true,view:window,clientX:x,clientY:y,button:0,buttons:0}));}
    }catch(e){}
  };
  var __bakePipelineActive=false,__bakePipeDt=33.3333,__bakePipeToken=0,__bakePipeAllowed=0,__bakePipeTotal=0;
  var __bakePipePrimeCount=0,__bakePipeDirtyCooldown=0;
  var __bakePipeRafId=0,__bakePipeFallbackId=0,__bakePipeFallbackStreak=0,__bakePipeLastWasDirty=false;
  var __bakeExternalDirty=false,__bakeAlwaysDirty=false,__bakeDomObs=null,__bakeExtListeners=false;
  function __bakeMarkExternalDirty(){__bakeExternalDirty=true;}
  function __detectBakeAlwaysDirty(){
    if(__bakeAlwaysDirty)return true;
    try{
      if(document.querySelector('video,svg')){__bakeAlwaysDirty=true;return true;}
      var imgs=document.querySelectorAll('img');
      for(var i=0;i<imgs.length;i++){
        var src=((imgs[i].currentSrc||imgs[i].src||'')+'').toLowerCase();
        if(src&&(src.indexOf('.gif')>=0||src.indexOf('.webp')>=0||src.indexOf('image/gif')>=0||src.indexOf('image/webp')>=0)){
          __bakeAlwaysDirty=true;return true;
        }
      }
    }catch(e){}
    return false;
  }
  function __nudgeBakePixel(){
    if(!__vNudgeEl)return;
    __vNudgeFlip=!__vNudgeFlip;
    __vNudgeEl.style.backgroundColor=__vNudgeFlip?'rgba(0,0,0,0.008)':'rgba(0,0,0,0.004)';
  }
  function __stepVirtualOnce(dt){
    __vPerfNow+=dt;__vDateNow+=dt;
    var fired=0;
    while(fired<64){
      var nextId=null,nextDue=Infinity;
      var keys=Object.keys(__timers);
      for(var i=0;i<keys.length;i++){var k=keys[i],t=__timers[k];if(t&&!t.nat&&t.due<=__vPerfNow&&t.due<nextDue){nextDue=t.due;nextId=k;}}
      if(!nextId)break;
      var cur=__timers[nextId];if(!cur)continue;
      fired++;
      if(!cur.rep)delete __timers[nextId];
      else{cur.due+=Math.max(1,cur.delay);cur.rem=cur.delay;}
      try{cur.fn.apply(window,cur.args);}catch(e){}
    }
    var activeAnims=0;
    try{
      if(document.getAnimations){
        var anims=document.getAnimations();
        for(var j=0;j<anims.length;j++){
          var a=anims[j];
          if(a&&a.playState!=='finished'&&a.playState!=='idle'&&(!a.timeline||typeof DocumentTimeline!=='function'||a.timeline instanceof DocumentTimeline)){
            activeAnims++;
            if(a.playState==='running'){try{a.pause();}catch(e){}}
            if(typeof a.currentTime==='number'&&isFinite(a.currentTime)){try{a.currentTime+=dt;}catch(e){}}
          }
        }
      }
    }catch(e){}
    var q=__rafQ;__rafQ={};__rafCount=0;__rafCancelled={};
    var rKeys=Object.keys(q),rafRan=0;
    for(var r=0;r<rKeys.length;r++){var rid=rKeys[r];if(__rafCancelled[rid])continue;rafRan++;try{q[rid](__vPerfNow);}catch(e){}}
    var dirty=__bakeAlwaysDirty||__bakeExternalDirty||fired>0||rafRan>0||activeAnims>0;
    __bakeExternalDirty=false;
    return dirty;
  }
  function __stopBakePipelineTimers(){
    if(__bakePipeRafId){__natCancel(__bakePipeRafId);__bakePipeRafId=0;}
    if(__bakePipeFallbackId){__natClearTimeout(__bakePipeFallbackId);__bakePipeFallbackId=0;}
  }
  function __scheduleBakePipeTick(immediate){
    __stopBakePipelineTimers();
    if(!__bakePipelineActive||__bakePipeToken>=__bakePipeAllowed||__bakePipeToken>=__bakePipeTotal)return;
    if(immediate){
      __bakePipeFallbackId=__natSetTimeout(function(){__bakePipeFallbackId=0;__bakePipeTick(false);},0);
      return;
    }
    var fbMs=(__bakePipeFallbackStreak>=2)?16:35;
    __bakePipeFallbackId=__natSetTimeout(function(){__bakePipeFallbackId=0;__bakePipeTick(true);},fbMs);
    __bakePipeRafId=__natRaf(function(){__bakePipeRafId=0;__bakePipeTick(false);});
  }
  function __bakePipeTick(fromFallback){
    if(!__bakePipelineActive)return;
    __stopBakePipelineTimers();
    __bakePipeFallbackStreak=fromFallback?(__bakePipeFallbackStreak+1):0;
    var host=window.__mirageAudioHost;
    var hasResultCb=!!(host&&typeof host.onBakeStepResult==='function');
    while(__bakePipelineActive&&__bakePipeToken<__bakePipeAllowed&&__bakePipeToken<__bakePipeTotal){
      var tok=++__bakePipeToken;
      var dirty=true;
      try{
        var rawDirty=__stepVirtualOnce(__bakePipeDt);
        if(tok<=__bakePipePrimeCount+1){
          dirty=true;
          __bakePipeDirtyCooldown=rawDirty?2:0;
        }else if(rawDirty){
          dirty=true;
          __bakePipeDirtyCooldown=2;
        }else if(__bakePipeDirtyCooldown>0){
          dirty=true;
          __bakePipeDirtyCooldown--;
        }else{
          dirty=false;
        }
        if(dirty)__nudgeBakePixel();
      }catch(e){dirty=true;}
      __bakePipeLastWasDirty=dirty;
      var allow=-1;
      try{
        if(hasResultCb){allow=host.onBakeStepResult(tok|0,!!dirty)|0;}
        else if(host&&typeof host.onBakeStepDone==='function'){host.onBakeStepDone(tok|0);allow=tok+1;}
      }catch(e){allow=-1;}
      if(allow<0){__bakePipelineActive=false;__stopBakePipelineTimers();return;}
      __bakePipeAllowed=allow;
      if(dirty)break;
    }
    if(__bakePipelineActive&&__bakePipeToken<__bakePipeAllowed&&__bakePipeToken<__bakePipeTotal){
      __scheduleBakePipeTick(false);
    }
  }
  window.__mirageBakeHasActiveVideo=function(){
    try{
      var vs=document.querySelectorAll('video');
      for(var i=0;i<vs.length;i++){var v=vs[i];if(v&&v.readyState>=2&&!v.paused&&!v.ended&&(v.videoWidth>0||v.duration>0))return true;}
    }catch(e){}
    return false;
  };
  window.__mirageBakeEnterStepped=function(){
    if(!__bakeMode)return false;
    var wallNow=__natPerfNow();
    __vPerfNow=wallNow;
    __vDateNow=__natDateNow();
    __bakeStepped=true;
    __bakeExternalDirty=true;
    __bakeAlwaysDirty=false;
    __detectBakeAlwaysDirty();
    __cancelRafSched();
    Object.keys(__timers).forEach(function(id){
      var t=__timers[id];if(!t)return;
      if(t.nat){__natClearTimeout(t.nat);t.nat=0;t.rem=Math.max(0,t.due-wallNow);}
      t.due=__vPerfNow+t.rem;
    });
    try{
      if(document.getAnimations){
        var anims=document.getAnimations();
        for(var i=0;i<anims.length;i++){var a=anims[i];if(a&&a.playState==='running'&&(!a.timeline||typeof DocumentTimeline!=='function'||a.timeline instanceof DocumentTimeline)){try{a.pause();}catch(e){}}}
      }
    }catch(e){}
    try{
      if(!__vNudgeEl&&document.documentElement){
        var el=document.createElement('div');el.id='__mirage_bake_nudge';el.style.cssText='position:fixed;left:0;top:0;width:1px;height:1px;pointer-events:none;z-index:2147483647;background-color:rgba(0,0,0,0.004);opacity:1;transition:none!important;';(document.body||document.documentElement).appendChild(el);__vNudgeEl=el;
      }
    }catch(e){}
    try{
      if(!__bakeDomObs&&typeof MutationObserver==='function'){
        __bakeDomObs=new MutationObserver(function(recs){
          for(var i=0;i<recs.length;i++){
            var r=recs[i];
            if(r&&r.target===__vNudgeEl)continue;
            __bakeExternalDirty=true;
            if(!__bakeAlwaysDirty&&r&&r.addedNodes&&r.addedNodes.length){__detectBakeAlwaysDirty();}
            break;
          }
        });
        __bakeDomObs.observe(document,{subtree:true,childList:true,attributes:true,characterData:true});
      }
      if(!__bakeExtListeners){
        __bakeExtListeners=true;
        window.addEventListener('load',__bakeMarkExternalDirty,true);
        window.addEventListener('message',__bakeMarkExternalDirty,true);
      }
    }catch(e){}
    return true;
  };
  window.__mirageBakeSetAudioCapture=function(on){__bakeCapOn=!!on;return __bakeCapOn;};
  window.__mirageBakeSetAudioThrottle=function(on,fps){__bakeAudioThrottle=!!on;__bakeAudioThrottleFps=(typeof fps==='number'&&isFinite(fps)&&fps>=1&&fps<=60)?fps:4;__nextRaf=0;return __bakeAudioThrottle;};
  window.__mirageBakeHasAudioSources=function(){
    if(__bakeNonSilentSeen)return true;
    var list=__allMedia();
    for(var i=0;i<list.length;i++){
      var el=list[i];if(!el||el.ended)continue;
      if(el.tagName==='AUDIO'){
        var m=__mediaMuted.has(el)?!!__mediaMuted.get(el):__readMuted(el);
        var v=__mediaVol.has(el)?__mediaVol.get(el):__readVol(el);
        if(!__blocked()&&!m&&!(typeof v==='number'&&v<=0)&&(!el.paused||el.autoplay||el.__wrPlayReq))return true;
      }else if(el.tagName==='VIDEO'){
        if(__isMediaAudible(el))return true;
      }
    }
    var hasCtx=false;
    __ctxs.forEach(function(ctx){if(ctx&&ctx.state!=='closed'&&ctx!==__bakeMediaCtx&&__ctxHasSource.get(ctx))hasCtx=true;});
    return hasCtx;
  };
  window.__mirageBakeAudioProbeState=function(){
    if(window.__mirageBakeHasAudioSources())return 2;
    var list=__allMedia();
    if(list.length>0)return 1;
    var hasCandidateCtx=false;
    __ctxs.forEach(function(ctx){if(ctx&&ctx.state!=='closed'&&ctx!==__bakeMediaCtx)hasCandidateCtx=true;});
    return hasCandidateCtx?1:0;
  };
  window.__mirageBakeStopPipeline=function(){
    __bakePipelineActive=false;
    __stopBakePipelineTimers();
  };
  window.__mirageBakeStartPipeline=function(dtMs,totalSteps,initialAllowed,primeCount){
    if(!__bakeStepped)return false;
    __stopBakePipelineTimers();
    __bakePipeDt=(typeof dtMs==='number'&&isFinite(dtMs)&&dtMs>0)?dtMs:33.3333;
    __bakePipeTotal=Math.max(0,totalSteps|0);
    __bakePipePrimeCount=Math.max(0,primeCount|0);
    __bakePipeDirtyCooldown=0;
    __bakePipeToken=0;
    __bakePipeAllowed=Math.max(0,initialAllowed|0);
    __bakePipeFallbackStreak=0;
    __bakePipeLastWasDirty=false;
    __bakePipelineActive=__bakePipeTotal>0;
    if(__bakePipelineActive&&__bakePipeAllowed>0){__scheduleBakePipeTick(false);}
    return __bakePipelineActive;
  };
  window.__mirageBakeResume=function(allowed){
    if(!__bakePipelineActive)return;
    var a=allowed|0;
    if(a>__bakePipeAllowed)__bakePipeAllowed=a;
    if(!__bakePipeRafId&&!__bakePipeFallbackId&&__bakePipeToken<__bakePipeAllowed&&__bakePipeToken<__bakePipeTotal){
      __scheduleBakePipeTick(!__bakePipeLastWasDirty);
    }
  };
  window.__mirageBakeWarmupBatch=function(dtMs,count,token,nudgeAtEnd){
    var dt=(typeof dtMs==='number'&&isFinite(dtMs)&&dtMs>0)?dtMs:33.3333;
    var n=Math.max(1,Math.min(120,count|0));
    var anyDirty=false;
    try{
      for(var i=0;i<n;i++){if(__stepVirtualOnce(dt))anyDirty=true;}
      if(nudgeAtEnd)__nudgeBakePixel();
    }finally{
      try{
        var host=window.__mirageAudioHost;
        if(host&&typeof host.onBakeStepResult==='function')host.onBakeStepResult(token|0,!!(nudgeAtEnd||anyDirty));
        else if(host&&typeof host.onBakeStepDone==='function')host.onBakeStepDone(token|0);
      }catch(e){}
    }
  };
  window.__mirageBakeExitStepped=function(){
    __bakePipelineActive=false;__stopBakePipelineTimers();
    __bakeStepped=false;__bakeCapOn=false;__bakeAudioThrottle=false;__bakeAudioThrottleFps=4;
    try{if(__bakeDomObs){__bakeDomObs.disconnect();__bakeDomObs=null;}}catch(e){}
    try{if(__bakeExtListeners){__bakeExtListeners=false;window.removeEventListener('load',__bakeMarkExternalDirty,true);window.removeEventListener('message',__bakeMarkExternalDirty,true);}}catch(e){}
    try{if(__vNudgeEl&&__vNudgeEl.parentNode){__vNudgeEl.parentNode.removeChild(__vNudgeEl);}__vNudgeEl=null;}catch(e){}
  };
  window.__mirageBakeStep=function(dtMs,token){
    var dt=(typeof dtMs==='number'&&isFinite(dtMs)&&dtMs>0)?dtMs:33.3333;
    var ran=false,fallback=0;
    function runStep(){
      if(ran)return;ran=true;
      if(fallback){__natClearTimeout(fallback);fallback=0;}
      var dirty=true;
      try{
        dirty=__stepVirtualOnce(dt);
        if(dirty)__nudgeBakePixel();
      }finally{
        try{
          var host=window.__mirageAudioHost;
          if(host&&typeof host.onBakeStepResult==='function')host.onBakeStepResult(token|0,!!dirty);
          else if(host&&typeof host.onBakeStepDone==='function')host.onBakeStepDone(token|0);
        }catch(e){}
      }
    }
    fallback=__natSetTimeout(runStep,35);
    __natRaf(runStep);
  };
  __applyAudio();
  try{if(window.__mirageAudioHost&&typeof window.__mirageAudioHost.onShimReady==='function')window.__mirageAudioHost.onShimReady();}catch(e){}
