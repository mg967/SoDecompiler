/*
 * Live2D 真渲染（Cubism Core + 原生 WebGL）
 * 只做「看清模型」这件事：解析 moc3 的 drawable 网格，按纹理 + uv 画出来，支持遮罩(stencil)。
 * 由 Android 侧注入 window.__SOD_MODEL（模型目录的 http 前缀），通过 fetch 读文件。
 */
(function () {
  'use strict';

  var msgEl = document.getElementById('msg');
  function log(s) { if (msgEl) msgEl.textContent = s || ''; }

  var canvas = document.getElementById('c');
  var gl = canvas.getContext('webgl', {
    alpha: true, antialias: true, premultipliedAlpha: false,
    stencil: true, depth: false, preserveDrawingBuffer: false
  });
  if (!gl) { log('这台设备的 WebGL 不可用，Live2D 渲染不了'); return; }

  var VERT = [
    'attribute vec2 aPos;',
    'attribute vec2 aUV;',
    'uniform vec2 uScale;',
    'uniform vec2 uOffset;',
    'varying vec2 vUV;',
    'void main(){',
    '  gl_Position = vec4(aPos * uScale + uOffset, 0.0, 1.0);',
    '  vUV = vec2(aUV.x, 1.0 - aUV.y);',
    '}'
  ].join('\n');

  var FRAG = [
    'precision mediump float;',
    'varying vec2 vUV;',
    'uniform sampler2D uTex;',
    'uniform float uOpacity;',
    'void main(){',
    '  vec4 c = texture2D(uTex, vUV);',
    '  gl_FragColor = vec4(c.rgb, c.a * uOpacity);',
    '}'
  ].join('\n');

  function compile(type, src) {
    var s = gl.createShader(type);
    gl.shaderSource(s, src);
    gl.compileShader(s);
    if (!gl.getShaderParameter(s, gl.COMPILE_STATUS)) throw new Error('shader: ' + gl.getShaderInfoLog(s));
    return s;
  }

  var prog = gl.createProgram();
  gl.attachShader(prog, compile(gl.VERTEX_SHADER, VERT));
  gl.attachShader(prog, compile(gl.FRAGMENT_SHADER, FRAG));
  gl.linkProgram(prog);
  if (!gl.getProgramParameter(prog, gl.LINK_STATUS)) throw new Error('link: ' + gl.getProgramInfoLog(prog));
  gl.useProgram(prog);
  var aPos = gl.getAttribLocation(prog, 'aPos');
  var aUV = gl.getAttribLocation(prog, 'aUV');
  var uScale = gl.getUniformLocation(prog, 'uScale');
  var uOffset = gl.getUniformLocation(prog, 'uOffset');
  var uOpacity = gl.getUniformLocation(prog, 'uOpacity');
  var uTex = gl.getUniformLocation(prog, 'uTex');
  gl.enableVertexAttribArray(aPos);
  gl.enableVertexAttribArray(aUV);

  var state = { model: null, canvasinfo: null, drawables: null, textures: [], bbox: null, zoom: 1, panX: 0, panY: 0, info: '' };

  function joinUrl(base, rel) {
    rel = String(rel || '').replace(/^\.\//, '').replace(/\\/g, '/');
    return base.replace(/\/+$/, '') + '/' + rel.split('/').map(encodeURIComponent).join('/');
  }

  function fetchJson(url) {
    return fetch(url, { cache: 'no-store' }).then(function (r) {
      if (!r.ok) throw new Error('读不到 ' + url + '（HTTP ' + r.status + '）');
      return r.json();
    });
  }
  function fetchBuf(url) {
    return fetch(url, { cache: 'no-store' }).then(function (r) {
      if (!r.ok) throw new Error('读不到 ' + url + '（HTTP ' + r.status + '）');
      return r.arrayBuffer();
    });
  }
  function loadImage(url) {
    return new Promise(function (res, rej) {
      var img = new Image();
      img.onload = function () { res(img); };
      img.onerror = function () { rej(new Error('纹理加载失败 ' + url)); };
      img.src = url;
    });
  }

  // ---- 纹理上传
  function makeTexture(img) {
    var t = gl.createTexture();
    gl.bindTexture(gl.TEXTURE_2D, t);
    gl.pixelStorei(gl.UNPACK_PREMULTIPLY_ALPHA_WEBGL, false);
    gl.pixelStorei(gl.UNPACK_FLIP_Y_WEBGL, false);
    gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, gl.RGBA, gl.UNSIGNED_BYTE, img);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
    return t;
  }

  // ---- drawable 的几何缓存（Core 每帧 update 后会重排，所以每帧读一次引用即可）
  function drawableGeom(d, i) {
    var arr = function (v) {
      if (!v) return null;
      var e = v[i];
      return (e && typeof e.length === 'number') ? e : v;
    };
    var pos = arr(d.vertexPositions);
    var uv = arr(d.vertexUvs);
    var idx = arr(d.indices);
    var vc = d.vertexCounts ? d.vertexCounts[i] : (pos.length / 2);
    var ic = d.indexCounts ? d.indexCounts[i] : idx.length;
    return { pos: pos, uv: uv, idx: idx, vc: vc, ic: ic };
  }

  function computeBBox() {
    var d = state.drawables, minX = 1e9, minY = 1e9, maxX = -1e9, maxY = -1e9, any = false;
    var vs = d.vertexPositions;
    var perDrawable = (vs && vs[0] && vs[0].length !== undefined);
    var n = d.count;
    for (var i = 0; i < n; i++) {
      var pos = perDrawable ? vs[i] : vs;
      if (!pos) continue;
      var count = perDrawable ? pos.length : Math.min(pos.length, (d.vertexCounts ? d.vertexCounts[i] * 2 : pos.length));
      for (var k = 0; k + 1 < count; k += 2) {
        var x = pos[k], y = pos[k + 1];
        if (!isFinite(x) || !isFinite(y)) continue;
        if (x < minX) minX = x; if (x > maxX) maxX = x;
        if (y < minY) minY = y; if (y > maxY) maxY = y;
        any = true;
      }
    }
    if (!any) return null;
    return { minX: minX, minY: minY, maxX: maxX, maxY: maxY };
  }

  function resize() {
    var dpr = Math.min(window.devicePixelRatio || 1, 2);
    var w = Math.max(1, Math.round(canvas.clientWidth * dpr));
    var h = Math.max(1, Math.round(canvas.clientHeight * dpr));
    if (canvas.width !== w || canvas.height !== h) { canvas.width = w; canvas.height = h; }
    gl.viewport(0, 0, w, h);
  }

  function bindGeom(g) {
    var pb = g.posBuf || (g.posBuf = gl.createBuffer());
    gl.bindBuffer(gl.ARRAY_BUFFER, pb);
    gl.bufferData(gl.ARRAY_BUFFER, g.pos.subarray(0, g.vc * 2), gl.DYNAMIC_DRAW);
    gl.vertexAttribPointer(aPos, 2, gl.FLOAT, false, 0, 0);

    var ub = g.uvBuf || (g.uvBuf = gl.createBuffer());
    gl.bindBuffer(gl.ARRAY_BUFFER, ub);
    gl.bufferData(gl.ARRAY_BUFFER, g.uv.subarray(0, g.vc * 2), gl.STATIC_DRAW);
    gl.vertexAttribPointer(aUV, 2, gl.FLOAT, false, 0, 0);

    var ib = g.idxBuf || (g.idxBuf = gl.createBuffer());
    gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER, ib);
    gl.bufferData(gl.ELEMENT_ARRAY_BUFFER, g.idx.subarray(0, g.ic), gl.STATIC_DRAW);
    return ib;
  }

  function draw() {
    if (!state.model) return;
    resize();
    var d = state.drawables;
    state.model.update();

    gl.clearColor(0, 0, 0, 0);
    gl.clearStencil(0);
    gl.clear(gl.COLOR_BUFFER_BIT | gl.STENCIL_BUFFER_BIT);

    var bb = state.bbox || computeBBox();
    state.bbox = bb;
    if (!bb) { log('模型里没有任何网格数据'); return; }
    var cx = (bb.minX + bb.maxX) / 2, cy = (bb.minY + bb.maxY) / 2;
    var bw = Math.max(1e-4, bb.maxX - bb.minX), bh = Math.max(1e-4, bb.maxY - bb.minY);
    var vw = canvas.width, vh = canvas.height;
    var fit = Math.min(vw / bw, vh / bh) * 0.92 * state.zoom;
    var sx = fit * 2 / vw, sy = fit * 2 / vh;

    gl.uniform2f(uScale, sx, -sy);
    gl.uniform2f(uOffset, -cx * sx + (state.panX * 2 / vw), cy * sy + (state.panY * 2 / vh));

    gl.enable(gl.BLEND);
    gl.blendFuncSeparate(gl.SRC_ALPHA, gl.ONE_MINUS_SRC_ALPHA, gl.ONE, gl.ONE_MINUS_SRC_ALPHA);
    gl.disable(gl.DEPTH_TEST);

    var count = d.count;
    var order = [];
    for (var oi = 0; oi < count; oi++) order.push(oi);
    if (d.renderOrders) order.sort(function (a, b) { return d.renderOrders[a] - d.renderOrders[b]; });
    for (var oi = 0; oi < order.length; oi++) {
      var i = order[oi];
      var opa = d.opacities ? d.opacities[i] : 1;
      if (!(opa > 0.001)) continue;
      var texIdx = d.textureIndices ? d.textureIndices[i] : 0;
      var tex = state.textures[texIdx] || state.textures[0];
      if (!tex) continue;
      var g = drawableGeom(d, i);
      if (!g.pos || !g.uv || !g.idx || g.ic <= 0) continue;

      // ---- 遮罩：把 mask drawable 的 alpha 写进 stencil，再按 stencil 画本体
      var maskCount = d.maskCounts ? d.maskCounts[i] : 0;
      var useStencil = false;
      if (maskCount > 0 && d.masks && d.masks[i]) {
        gl.enable(gl.STENCIL_TEST);
        gl.clear(gl.STENCIL_BUFFER_BIT);
        gl.colorMask(false, false, false, false);
        gl.stencilFunc(gl.ALWAYS, 0, 0xff);
        gl.stencilOp(gl.KEEP, gl.KEEP, gl.INCR);
        gl.uniform1f(uOpacity, 1.0);
        gl.uniform1i(uTex, 0);
        for (var m = 0; m < maskCount; m++) {
          var mi = d.masks[i][m];
          var mg = drawableGeom(d, mi);
          var mtex = state.textures[d.textureIndices ? d.textureIndices[mi] : 0] || state.textures[0];
          if (!mg.pos || !mg.uv || !mg.idx || mg.ic <= 0 || !mtex) continue;
          bindGeom(mg);
          gl.activeTexture(gl.TEXTURE0);
          gl.bindTexture(gl.TEXTURE_2D, mtex);
          gl.drawElements(gl.TRIANGLES, mg.ic, gl.UNSIGNED_SHORT, 0);
        }
        gl.colorMask(true, true, true, true);
        gl.stencilFunc(gl.EQUAL, maskCount, 0xff);
        gl.stencilOp(gl.KEEP, gl.KEEP, gl.KEEP);
        useStencil = true;
      }

      bindGeom(g);
      gl.activeTexture(gl.TEXTURE0);
      gl.bindTexture(gl.TEXTURE_2D, tex);
      gl.uniform1i(uTex, 0);
      gl.uniform1f(uOpacity, 1.0);
      gl.drawElements(gl.TRIANGLES, g.ic, gl.UNSIGNED_SHORT, 0);

      if (useStencil) gl.disable(gl.STENCIL_TEST);
    }
  }

  function loop() { try { draw(); } catch (e) { log('渲染出错：' + e.message); } requestAnimationFrame(loop); }

  // ---- 对外接口（Android 通过 evaluateJavascript 调用）
  window.sodLoadModel = function (baseUrl, extraInfo) {
    state.info = extraInfo || '';
    log('正在加载模型…');
    return fetchJson(joinUrl(baseUrl, 'model.json')).then(function (cfg) {
      var refs = cfg.FileReferences || {};
      var mocName = refs.Moc;
      if (!mocName) throw new Error('model3.json 里没有 Moc 字段');
      var texNames = refs.Textures || [];
      return Promise.all([
        fetchBuf(joinUrl(baseUrl, mocName)),
        Promise.all(texNames.map(function (n) { return loadImage(joinUrl(baseUrl, n)).then(function (img) { return img; }); }))
      ]);
    }).then(function (r) {
      var mocBuf = r[0], texImgs = r[1];
      var moc = Live2DCubismCore.Moc.fromArrayBuffer(mocBuf);
      if (!moc) throw new Error('moc3 解析失败（版本不被这个 Core 支持？）');
      var model = Live2DCubismCore.Model.fromMoc(moc);
      if (!model) throw new Error('moc3 建模型失败');
      model.update();
      state.model = model;
      state.drawables = model.drawables;
      state.canvasinfo = model.canvasinfo;
      state.bbox = null;
      state.textures = texImgs.map(makeTexture);
      state.zoom = 1; state.panX = 0; state.panY = 0;
      var ci = state.canvasinfo || {};
      log((state.info ? state.info + ' · ' : '') +
          '画布 ' + Math.round(ci.CanvasWidth || 0) + '×' + Math.round(ci.CanvasHeight || 0) +
          ' · 图层 ' + state.drawables.count + ' · 纹理 ' + state.textures.length);
      return true;
    }).catch(function (e) {
      log('加载失败：' + e.message);
      throw e;
    });
  };

  window.sodZoom = function (f) { state.zoom = Math.min(6, Math.max(0.2, state.zoom * f)); };
  window.sodPan = function (dx, dy) { state.panX += dx; state.panY += dy; };
  window.sodReset = function () { state.zoom = 1; state.panX = 0; state.panY = 0; };
  window.sodHit = function () { return state.model ? state.drawables.count : 0; };

  // ---- 手势：单指拖动平移，双指捏合缩放（WebView 里直接吃 touch 事件）
  var touch = { mode: 0, x: 0, y: 0, d0: 0, z0: 1 };
  function dist(t) {
    var dx = t[0].clientX - t[1].clientX, dy = t[0].clientY - t[1].clientY;
    return Math.sqrt(dx * dx + dy * dy) || 1;
  }
  canvas.addEventListener('touchstart', function (e) {
    if (e.touches.length >= 2) { touch.mode = 2; touch.d0 = dist(e.touches); touch.z0 = state.zoom; }
    else if (e.touches.length === 1) { touch.mode = 1; touch.x = e.touches[0].clientX; touch.y = e.touches[0].clientY; }
    e.preventDefault();
  }, { passive: false });
  canvas.addEventListener('touchmove', function (e) {
    if (touch.mode === 2 && e.touches.length >= 2) {
      var f = dist(e.touches) / touch.d0;
      state.zoom = Math.min(6, Math.max(0.2, touch.z0 * f));
    } else if (touch.mode === 1 && e.touches.length === 1) {
      var dpr = Math.min(window.devicePixelRatio || 1, 2);
      state.panX += (e.touches[0].clientX - touch.x) * dpr;
      state.panY -= (e.touches[0].clientY - touch.y) * dpr;
      touch.x = e.touches[0].clientX; touch.y = e.touches[0].clientY;
    }
    e.preventDefault();
  }, { passive: false });
  canvas.addEventListener('touchend', function () { touch.mode = 0; }, { passive: true });

  requestAnimationFrame(loop);
})();
