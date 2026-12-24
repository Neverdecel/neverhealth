// Shared helpers for the neverhealth mockups: data access, Dutch formatting, theme colours, WebGL2.
'use strict';
window.nh = (() => {
  const D = window.NH;
  const esc = s => String(s ?? '').replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[c]);
  const pd = s => { const [y, m, d] = s.slice(0, 10).split('-').map(Number); return new Date(y, m - 1, d); };
  const iso = d => `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
  const addDays = (s, n) => { const d = pd(s); d.setDate(d.getDate() + n); return iso(d); };
  const day = (s, o = { weekday: 'short', day: 'numeric', month: 'short' }) => pd(s).toLocaleDateString('nl-NL', o).replace(/\.$/, '');
  // m = minutes after 12:00 on the day before the row's date
  const clock = m => { const t = ((Math.round(m) + 720) % 1440 + 1440) % 1440; return `${String(Math.floor(t / 60)).padStart(2, '0')}:${String(t % 60).padStart(2, '0')}`; };
  const dur = s => { const m = Math.round(s / 60); return `${Math.floor(m / 60)} u ${String(m % 60).padStart(2, '0')} min`; };
  const num = (v, dec = 0) => v == null || Number.isNaN(v) ? '–' : v.toLocaleString('nl-NL', { minimumFractionDigits: dec, maximumFractionDigits: dec });
  const signed = (v, dec = 0) => (v > 0 ? '+' : v < 0 ? '−' : '±') + num(Math.abs(v), dec);
  const median = a => { const s = a.filter(v => v != null && !Number.isNaN(v)).sort((x, y) => x - y); if (!s.length) return null; const h = s.length >> 1; return s.length % 2 ? s[h] : (s[h - 1] + s[h]) / 2; };
  const quantile = (s, q) => { if (!s.length) return null; const i = (s.length - 1) * q, lo = Math.floor(i); return s[lo] + (s[Math.min(lo + 1, s.length - 1)] - s[lo]) * (i - lo); };

  const label = { night_hrv: 'HRV', night_hr: 'Hartslag', night_breathing: 'Ademhaling', sleep_score: 'Sleep score', sleep: 'Sleep-score (eigen)', sleep_duration: 'Slaapduur', skin_temp: 'Huidtemperatuur' };
  const unit = { night_hrv: 'ms', night_hr: 'bpm', night_breathing: '/min', sleep_score: '', sleep: '', sleep_duration: '', skin_temp: '°C' };
  // value of a baseline metric as text
  const fmtMetric = (m, v) => m === 'sleep_duration' ? dur(v * 3600) : m === 'skin_temp' ? `${signed(v, 1)} °C` : `${num(v, D?.metrics[m]?.decimals ?? 0)}${unit[m] ? ' ' + unit[m] : ''}`;

  const base = {};
  for (const [d, m, v, b, s, n] of D?.baselines ?? []) (base[d] ??= {})[m] = { v, b, s, n, z: v != null && b != null ? (v - b) / s : null };
  const byDate = Object.fromEntries((D?.daily ?? []).map(r => [r.date, r]));

  function header() {
    const el = document.getElementById('src');
    if (el && D) el.textContent = `${D.source === 'demo' ? 'Demodata' : 'Eigen data'} · export ${day(D.generated_at, { day: 'numeric', month: 'short' })} ${D.generated_at.slice(11, 16)}`;
  }
  function missing(main) {
    main.innerHTML = `<div class="empty wrap"><h1>Nog geen data voor de mockups</h1><p class="sub">Maak eerst een export. Die blijft op deze machine.</p>
      <div class="copy"><code>uv run python ui/export_data.py</code></div><p class="sub">Of met je eigen data: <code>--data-dir data</code>. Herlaad daarna deze pagina.</p></div>`;
  }

  // CSS colour (custom property) -> [r,g,b] in 0..1, resolved for the current theme
  const probe = document.createElement('i');
  probe.style.display = 'none';
  document.body.append(probe);
  function rgb(name) {
    probe.style.color = `var(${name})`;
    const c = getComputedStyle(probe).color, n = c.match(/[\d.]+/g).map(Number);
    return c.startsWith('color(') ? n.slice(0, 3) : n.slice(0, 3).map(x => x / 255);
  }
  function onTheme(cb) {
    matchMedia('(prefers-color-scheme: dark)').addEventListener('change', cb);
    new MutationObserver(cb).observe(document.documentElement, { attributes: true, attributeFilter: ['data-theme'] });
  }
  const reduced = matchMedia('(prefers-reduced-motion: reduce)').matches;

  // --- WebGL2: one full-screen triangle, everything else happens in the fragment shader
  function gl2(canvas) {
    const gl = canvas.getContext('webgl2', { antialias: false, alpha: false });
    if (!gl) throw new Error('WebGL2 is niet beschikbaar in deze browser.');
    return gl;
  }
  function program(gl, fs) {
    const vs = '#version 300 es\nin vec2 p;void main(){gl_Position=vec4(p,0.,1.);}';
    const sh = (type, src) => {
      const s = gl.createShader(type); gl.shaderSource(s, src); gl.compileShader(s);
      if (!gl.getShaderParameter(s, gl.COMPILE_STATUS)) throw new Error(gl.getShaderInfoLog(s));
      return s;
    };
    const pr = gl.createProgram();
    gl.attachShader(pr, sh(gl.VERTEX_SHADER, vs)); gl.attachShader(pr, sh(gl.FRAGMENT_SHADER, fs)); gl.linkProgram(pr);
    if (!gl.getProgramParameter(pr, gl.LINK_STATUS)) throw new Error(gl.getProgramInfoLog(pr));
    const vao = gl.createVertexArray(); gl.bindVertexArray(vao);
    gl.bindBuffer(gl.ARRAY_BUFFER, gl.createBuffer());
    gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([-1, -1, 3, -1, -1, 3]), gl.STATIC_DRAW);
    const loc = gl.getAttribLocation(pr, 'p'); gl.enableVertexAttribArray(loc); gl.vertexAttribPointer(loc, 2, gl.FLOAT, false, 0, 0);
    const cache = {}, U = name => (name in cache ? cache[name] : (cache[name] = gl.getUniformLocation(pr, name)));
    return {
      use() { gl.useProgram(pr); gl.bindVertexArray(vao); },
      f(name, ...v) { gl[`uniform${v.length}f`](U(name), ...v); },
      v3(name, a) { gl.uniform3f(U(name), a[0], a[1], a[2]); },
      t(name, unit, tex) { gl.activeTexture(gl.TEXTURE0 + unit); gl.bindTexture(gl.TEXTURE_2D, tex); gl.uniform1i(U(name), unit); },
      draw() { gl.drawArrays(gl.TRIANGLES, 0, 3); },
    };
  }
  // RG float texture: R = value (0..1), G = 1 where there is a measurement
  function tex(gl, w, h, data, linear, old) {
    const t = old || gl.createTexture();
    gl.bindTexture(gl.TEXTURE_2D, t);
    gl.pixelStorei(gl.UNPACK_ALIGNMENT, 1);
    gl.texImage2D(gl.TEXTURE_2D, 0, gl.RG16F, w, h, 0, gl.RG, gl.FLOAT, data);
    const f = linear ? gl.LINEAR : gl.NEAREST;
    for (const [k, v] of [[gl.TEXTURE_MIN_FILTER, f], [gl.TEXTURE_MAG_FILTER, f], [gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE], [gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE]]) gl.texParameteri(gl.TEXTURE_2D, k, v);
    return t;
  }
  function fit(canvas) {
    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    const w = Math.max(1, Math.round(canvas.clientWidth * dpr)), h = Math.max(1, Math.round(canvas.clientHeight * dpr));
    if (canvas.width !== w || canvas.height !== h) { canvas.width = w; canvas.height = h; }
    return { w, h, dpr };
  }
  // shared GLSL: anti-aliased 1-D line coverage and the recording-paper grid
  const glsl = `
float cover(float d,float w){return 1.-smoothstep(w*.5-.5,w*.5+.5,d);}
float gridDist(float v,float step,float pxPerUnit){return abs(fract(v/step+.5)-.5)*step*pxPerUnit;}`;

  function tip(el, fig, x, y, html) {
    if (html == null) { el.classList.remove('on'); return; }
    el.innerHTML = html;
    el.classList.add('on');
    const W = fig.clientWidth, w = el.offsetWidth, h = el.offsetHeight;
    let left = x + 16; if (left + w > W) left = x - w - 16; if (left < 0) left = Math.max(0, Math.min(W - w, x - w / 2));
    el.style.left = `${left}px`;
    el.style.top = `${Math.max(0, y - h - 12)}px`;
  }
  function copyButtons(root) {
    root.addEventListener('click', async e => {
      const b = e.target.closest('button[data-copy]'); if (!b) return;
      try { await navigator.clipboard.writeText(b.dataset.copy); b.textContent = 'Gekopieerd'; } catch { b.textContent = 'Selecteer'; }
      setTimeout(() => { b.textContent = 'Kopieer'; }, 1600);
    });
  }

  return { D, esc, pd, iso, addDays, day, clock, dur, num, signed, median, quantile, label, unit, fmtMetric, base, byDate,
    header, missing, rgb, onTheme, reduced, gl2, program, tex, fit, glsl, tip, copyButtons };
})();
