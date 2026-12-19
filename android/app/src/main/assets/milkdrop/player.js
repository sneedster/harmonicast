/* Shared TV and room-display renderer. No audio output, microphone or remote scripts. */
(function () {
  'use strict';
  const bank = window.hcPresets;
  const names = Object.keys(bank);
  const frequencies = [60, 125, 250, 500, 1000, 2000, 3500, 5000];
  function create(canvas, label, fail) {
    let stopped = false, running = false, raf = 0, last = 0, elapsed = 0, previous = -1;
    let order = [], cursor = 0, updated = -Infinity, raw = false;
    const bins = new Float32Array(8), smooth = new Float32Array(8);
    const bytes = new Uint8Array(1024).fill(128);
    const audio = {timeByteArray:bytes, timeByteArrayL:bytes, timeByteArrayR:bytes};
    const gl = canvas.getContext('webgl2', {antialias:false, alpha:false, preserveDrawingBuffer:true});
    if (!gl) throw Error('MilkDrop needs WebGL 2. Enable hardware acceleration or use another screen.');
    const dims = () => {
      const ratio = Math.min(1, 960 / Math.max(1,canvas.clientWidth), 640 / Math.max(1,canvas.clientHeight));
      return [Math.max(64, Math.round(canvas.clientWidth * ratio)),Math.max(64, Math.round(canvas.clientHeight * ratio))];
    };
    let [w,h] = dims();
    canvas.width=w; canvas.height=h;
    const engine = window.butterchurn.default || window.butterchurn;
    const viz = engine.createVisualizer(null,canvas,{width:w,height:h,meshWidth:32,meshHeight:24,pixelRatio:1});
    function next(blend) {
      if (!order.length) {
        order=names.map((_,i)=>i);
        for(let i=order.length-1;i>0;i--) {
          const j=Math.floor(Math.random()*(i+1)); [order[i],order[j]]=[order[j],order[i]];
        }
        if(order[order.length-1]===previous) order.reverse();
      }
      const id=order.pop();
      viz.loadPreset(bank[names[id]], blend && previous>=0 ? 2.5 : 0);
      label(names[id]);
      previous=id;
      elapsed=0;
    }
    function sample(now) {
      const fresh=now-updated<650;
      if(raw) { if(!fresh) bytes.fill(128); return; }
      // The paired display receives eight measured bands only. Reconstruct
      // an input for the preset FFT from those magnitudes, never stream audio.
      for(let j=0;j<8;j++) smooth[j]+=( (fresh?bins[j]:0)-smooth[j])*.45;
      for(let i=0;i<1024;i++) {
        let y=0;
        for(let j=0;j<8;j++) y+=smooth[j]*Math.sin((i/44100+now/1000)*frequencies[j]*Math.PI*2);
        bytes[i]=Math.max(0,Math.min(255,128+Math.round(34*y)));
      }
    }
    function draw(now) {
      const size=dims();
      if(size[0]!==w || size[1]!==h) { [w,h]=size; canvas.width=w; canvas.height=h; viz.setRendererSize(w,h); }
      const dt=last ? Math.min(.1,(now-last)/1000) : 1/30;
      last=now;
      elapsed+=dt;
      if(elapsed>32) next(true);
      sample(now);
      viz.render({audioLevels:audio,elapsedTime:dt});
    }
    function loop(now){
      if(!running || stopped) return;
      try {
        if(!last || now-last>=32) draw(now);
        raf=requestAnimationFrame(loop);
      } catch(e) { running=false; fail('This device could not render MilkDrop.'); }
    }
    function lost(e){ e.preventDefault(); if(!stopped) fail('The graphics device was reset. Reopen MilkDrop.'); }
    canvas.addEventListener('webglcontextlost',lost);
    next(false); draw(performance.now());
    return {
      play(value) {
        if(stopped || running===value) return;
        running=value; last=0;
        if(value) raf=requestAnimationFrame(loop); else cancelAnimationFrame(raf);
      },
      next() { if(stopped)return; next(running); if(!running)draw(performance.now()); },
      bands(values) {
        if(!Array.isArray(values)||values.length!==8)return;
        raw=false;updated=performance.now();
        for(let i=0;i<8;i++)bins[i]=Math.max(0,Math.min(1,Number(values[i])||0));
      },
      pcm(value) {
        if(!value)return;
        const s=atob(value); if(s.length!==1024)return;
        for(let i=0;i<1024;i++)bytes[i]=s.charCodeAt(i);
        raw=true;updated=performance.now();
      },
      destroy() {
        stopped=true; cancelAnimationFrame(raf);
        canvas.removeEventListener('webglcontextlost',lost);
        const ext=gl.getExtension('WEBGL_lose_context');if(ext) ext.loseContext();
      }
    };
  }
  window.HarmonicastMilk={create,count:names.length};
}());
