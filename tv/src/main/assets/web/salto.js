import { FilesetResolver, PoseLandmarker } from './mp/vision_bundle.mjs';
import { syntheticBody, packPose, ESSENTIAL, MOVES } from './sim-body.js';

/**
 * Browser client: the phone becomes the body sensor without installing anything.
 *
 * It only ships the 33 tracked points to the TV. Turning those into jumps, ducks and punches is
 * the TV's job, running the same Kotlin engine the native app uses — one implementation of the
 * rules, not two.
 */

const $ = (id) => document.getElementById(id);
const ui = {
  dot: $('dot'), status: $('status'), score: $('score'),
  video: $('video'), canvas: $('skeleton'), feedback: $('feedback'), hint: $('hint'),
  panel: $('panel'), panelText: $('panelText'), code: $('code'),
  connect: $('connect'), start: $('start'),
  meters: { air: $('mAir'), crouch: $('mCrouch'), lean: $('mLean'), leg: $('mLeg') },
};

const params = new URLSearchParams(location.search);
const SIMULATE = params.get('sim') === '1';
const POSE_HZ = 25;
const PREVIEW_MS = 100;          // el recuadro de la tele, a ~10 por segundo
const PREVIEW_MAX_SIDE = 168;    // más chico = encodear más rápido en el teléfono
const PREVIEW_QUALITY = 0.35;
/**
 * Above this many bytes waiting in the socket the link is behind, and anything else we push just
 * arrives later. Body frames and the thumbnail are both droppable — the freshest frame is what
 * matters — so under pressure we stop sending instead of queueing.
 */
const BUFFER_LIMIT = 24 * 1024;
const PREVIEW_BUFFER_LIMIT = 8 * 1024;

// Bones, mirroring com.salto.core.Lm.BONES so the phone draws the same figure as the TV.
const BONES = [
  [11, 12], [11, 13], [13, 15], [12, 14], [14, 16], [11, 23], [12, 24], [23, 24],
  [23, 25], [25, 27], [27, 31], [24, 26], [26, 28], [28, 32],
];
const JOINTS = [11, 12, 13, 14, 15, 16, 23, 24, 25, 26, 27, 28];

let socket = null;
let paired = false;
let landmarker = null;
let running = false;
let lastSent = 0;
let lastPreview = 0;
let feedbackTimer = 0;
let previewBusy = false;
const previewCanvas = document.createElement('canvas');
const perf = { frames: 0, dropped: 0, detectMs: 0, since: 0, fps: 0 };

function setStatus(text, kind) {
  ui.status.textContent = text;
  ui.dot.className = 'dot' + (kind ? ' ' + kind : '');
}

// ---------------------------------------------------------------- link to the TV

function connect(code) {
  if (socket) { try { socket.close(); } catch (_) {} }
  const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
  setStatus('Conectando con la tele…', 'wait');
  socket = new WebSocket(proto + '//' + location.host + '/ws');

  socket.onopen = () => send({ t: 'hello', code, device: deviceName(), protocol: 3, player: playerName() });

  socket.onmessage = (event) => {
    let msg;
    try { msg = JSON.parse(event.data); } catch (_) { return; }
    switch (msg.t) {
      case 'welcome':
        paired = true;
        setStatus('Conectado a ' + (msg.tv || 'la tele'), 'ok');
        ui.panel.classList.add('hidden');
        localStorage.setItem('salto.code', code);
        startSensing();
        break;
      case 'reject':
        paired = false;
        setStatus(msg.reason || 'La tele rechazó el código', null);
        ui.panel.classList.remove('hidden');
        break;
      case 'state':
        ui.score.textContent = msg.screen === 'playing' || msg.screen === 'countdown'
          ? `${msg.score} · x${msg.combo} · ♥${msg.lives}`
          : (msg.screen === 'over' ? `FIN ${msg.score}` : (msg.mode || ''));
        break;
      case 'fb':
        showFeedback(msg);
        break;
      case 'ping':
        send({ t: 'pong', ts: msg.ts });
        break;
    }
  };

  socket.onclose = () => {
    paired = false;
    setStatus('Se cortó con la tele, reintentando…', null);
    ui.panel.classList.remove('hidden');
    setTimeout(() => connect(code), 2500);
  };
  socket.onerror = () => setStatus('No pude conectarme a la tele', null);
}

function send(obj) {
  if (socket && socket.readyState === WebSocket.OPEN) socket.send(JSON.stringify(obj));
}

/** True when the socket is still chewing on what we already gave it. */
function linkBehind(limit = BUFFER_LIMIT) {
  return !socket || socket.readyState !== WebSocket.OPEN || socket.bufferedAmount > limit;
}

// Chrome freezes the device model in its user agent, so there is nothing useful to read: the TV
// just shows that this player came in through the browser.
const deviceName = () => 'navegador (web)';

/** Asked once, kept on the phone: it is what shows up on the records board. */
function playerName() {
  let name = localStorage.getItem('salto.name');
  if (!name) {
    const typed = (prompt('¿Cómo te anotamos en los récords?', '') || '').trim();
    name = (typed || 'JUGADOR').toUpperCase().slice(0, 10);
    localStorage.setItem('salto.name', name);
  }
  return name;
}

function showFeedback(msg) {
  const colors = {
    perfect: '#7cff4a', good: '#22e7ff', miss: '#ff3b5c',
    level: '#ffe24a', start: '#ffe24a', over: '#ff3b5c',
  };
  const buzz = { perfect: 40, good: 20, miss: 180, over: 300 };
  ui.feedback.textContent = msg.text || '';
  ui.feedback.style.color = colors[msg.kind] || '#fff';
  ui.feedback.classList.add('show');
  if (navigator.vibrate && buzz[msg.kind]) navigator.vibrate(buzz[msg.kind]);
  clearTimeout(feedbackTimer);
  feedbackTimer = setTimeout(() => ui.feedback.classList.remove('show'), 700);
}

// ---------------------------------------------------------------- body tracking

async function startSensing() {
  if (running) return;
  running = true;
  keepAwake();
  if (SIMULATE) { simulateLoop(); return; }

  try {
    const stream = await navigator.mediaDevices.getUserMedia({
      video: { facingMode: 'user', width: { ideal: 640 }, height: { ideal: 480 } },
      audio: false,
    });
    ui.video.srcObject = stream;
    await ui.video.play();
  } catch (e) {
    running = false;
    setStatus('Sin cámara: ' + e.name, null);
    ui.start.classList.remove('hidden');
    ui.panel.classList.remove('hidden');
    ui.panelText.textContent = 'Necesito la cámara para verte';
    return;
  }

  try {
    const files = await FilesetResolver.forVisionTasks('./mp');
    landmarker = await PoseLandmarker.createFromOptions(files, {
      baseOptions: { modelAssetPath: './mp/pose_landmarker_lite.task', delegate: 'GPU' },
      runningMode: 'VIDEO',
      numPoses: 1,
    });
  } catch (e) {
    // Older phones without WebGL for the delegate still work on the CPU.
    try {
      const files = await FilesetResolver.forVisionTasks('./mp');
      landmarker = await PoseLandmarker.createFromOptions(files, {
        baseOptions: { modelAssetPath: './mp/pose_landmarker_lite.task', delegate: 'CPU' },
        runningMode: 'VIDEO',
        numPoses: 1,
      });
    } catch (e2) {
      running = false;
      setStatus('No pude cargar el detector de cuerpo', null);
      return;
    }
  }

  ui.hint.classList.remove('hidden');
  detectLoop();
}

function detectLoop() {
  const canvas = ui.canvas;
  const ctx = canvas.getContext('2d');
  let lastVideoTime = -1;

  const useVideoCallback = typeof ui.video.requestVideoFrameCallback === 'function';
  const schedule = (fn) => {
    if (useVideoCallback) ui.video.requestVideoFrameCallback(() => fn());
    else requestAnimationFrame(fn);
  };

  const step = () => {
    if (!running) return;
    const video = ui.video;
    if (landmarker && video.readyState >= 2 && video.currentTime !== lastVideoTime) {
      lastVideoTime = video.currentTime;
      let result = null;
      const t0 = performance.now();
      try {
        result = landmarker.detectForVideo(video, t0);
      } catch (_) { /* a dropped frame is not worth stopping for */ }
      trackPerf(performance.now() - t0);
      const pose = result && result.landmarks && result.landmarks[0];
      if (pose) {
        shipPose(pose);
        draw(ctx, canvas, pose);
      } else {
        ctx.clearRect(0, 0, canvas.width, canvas.height);
      }
      shipPreview();
    }
    schedule(step);
  };
  schedule(step);
}

/**
 * Packs the landmarks exactly like com.salto.core.PoseCodec: x, y, visibility per point, with x
 * mirrored so "the player's left" is on the left of the frame, same as the native app.
 */
function shipPose(pose) {
  const now = performance.now();
  if (now - lastSent < 1000 / POSE_HZ) return;
  lastSent = now;
  if (linkBehind()) { perf.dropped++; return; }
  // Only the points the game reads, and no body state: the TV detects the moves with the shared
  // engine, so this frame is the whole control channel.
  send({ t: 'pose', ts: Math.round(now), lm: packPose(pose), idx: ESSENTIAL });
  updateMeters(pose);
}

/**
 * A small mirrored JPEG for the thumbnail on the TV, so whoever is watching sees who is playing.
 * Binary frames on the same socket; dropped silently if the link is busy.
 */
function shipPreview() {
  if (!paired || SIMULATE || previewBusy) return;
  // The thumbnail is the first thing to go when the link is tight: it is nice to have, the body
  // frames are the game.
  if (linkBehind(PREVIEW_BUFFER_LIMIT)) return;
  const now = performance.now();
  if (now - lastPreview < PREVIEW_MS) return;
  const video = ui.video;
  if (!video.videoWidth || !video.videoHeight) return;
  lastPreview = now;

  const scale = PREVIEW_MAX_SIDE / Math.max(video.videoWidth, video.videoHeight);
  const w = Math.max(1, Math.round(video.videoWidth * scale));
  const h = Math.max(1, Math.round(video.videoHeight * scale));
  if (previewCanvas.width !== w || previewCanvas.height !== h) {
    previewCanvas.width = w;
    previewCanvas.height = h;
  }
  const ctx = previewCanvas.getContext('2d');
  ctx.save();
  ctx.translate(w, 0);
  ctx.scale(-1, 1); // mirrored, like the phone preview and the native app
  ctx.drawImage(video, 0, 0, w, h);
  ctx.restore();
  previewBusy = true;
  previewCanvas.toBlob((blob) => {
    previewBusy = false;
    if (blob && !linkBehind(PREVIEW_BUFFER_LIMIT)) socket.send(blob);
  }, 'image/jpeg', PREVIEW_QUALITY);
}

function draw(ctx, canvas, pose) {
  const w = canvas.clientWidth;
  const h = canvas.clientHeight;
  if (canvas.width !== w || canvas.height !== h) { canvas.width = w; canvas.height = h; }
  ctx.clearRect(0, 0, w, h);

  // The video is object-fit: cover and mirrored; match that when placing the points.
  const videoAspect = (ui.video.videoWidth || 480) / (ui.video.videoHeight || 640);
  const viewAspect = w / h;
  let dw = w, dh = h;
  if (viewAspect > videoAspect) dh = w / videoAspect; else dw = h * videoAspect;
  const ox = (w - dw) / 2;
  const oy = (h - dh) / 2;
  const px = (p) => ox + (1 - p.x) * dw;
  const py = (p) => oy + p.y * dh;

  ctx.lineCap = 'round';
  ctx.strokeStyle = '#22e7ff';
  ctx.lineWidth = Math.max(4, w * 0.012);
  ctx.beginPath();
  for (const [a, b] of BONES) {
    const pa = pose[a], pb = pose[b];
    if (!pa || !pb) continue;
    ctx.moveTo(px(pa), py(pa));
    ctx.lineTo(px(pb), py(pb));
  }
  ctx.stroke();

  ctx.fillStyle = '#fff';
  for (const i of JOINTS) {
    const p = pose[i];
    if (!p) continue;
    ctx.beginPath();
    ctx.arc(px(p), py(p), Math.max(3, w * 0.008), 0, 6.2832);
    ctx.fill();
  }
  const nose = pose[0];
  if (nose) {
    ctx.beginPath();
    ctx.arc(px(nose), py(nose), Math.max(10, w * 0.03), 0, 6.2832);
    ctx.stroke();
  }
}

/**
 * Rough local read-out only, so the player can see the tracking react. The numbers that count are
 * the ones the TV computes.
 */
function updateMeters(pose) {
  const hipY = (pose[23].y + pose[24].y) / 2;
  const shY = (pose[11].y + pose[12].y) / 2;
  const torso = Math.max(0.03, Math.abs(hipY - shY));
  if (updateMeters.base === undefined) updateMeters.base = hipY;
  const base = updateMeters.base;
  const rise = (base - hipY) / torso;
  const drop = (hipY - base) / torso;
  const lean = Math.abs(((pose[11].x + pose[12].x) / 2) - 0.5) / torso;
  const legs = Math.abs(pose[27].y - pose[28].y) / torso;
  if (Math.abs(rise) < 0.12 && Math.abs(drop) < 0.12) updateMeters.base = base + (hipY - base) * 0.06;

  bar(ui.meters.air, rise / 0.36, '#ffe24a');
  bar(ui.meters.crouch, drop / 0.31, '#ffb020');
  bar(ui.meters.lean, lean / 0.68, '#ff9be0');
  bar(ui.meters.leg, legs / 0.24, '#7cff4a');
}

function bar(el, value, color) {
  const v = Math.max(0, Math.min(1, value || 0));
  el.style.setProperty('--v', (v * 100).toFixed(0) + '%');
  el.style.setProperty('--c', color);
}

/** Shown in the header: what this phone is really managing, and what the link is dropping. */
function trackPerf(detectMs) {
  perf.frames++;
  perf.detectMs += detectMs;
  const now = performance.now();
  if (perf.since === 0) perf.since = now;
  if (now - perf.since < 1000) return;
  perf.fps = Math.round((perf.frames * 1000) / (now - perf.since));
  const avg = Math.round(perf.detectMs / Math.max(1, perf.frames));
  ui.score.textContent = `${perf.fps} fps · ${avg} ms` + (perf.dropped ? ` · ${perf.dropped}↓` : '');
  perf.frames = 0;
  perf.detectMs = 0;
  perf.since = now;
}

async function keepAwake() {
  try {
    if ('wakeLock' in navigator) await navigator.wakeLock.request('screen');
  } catch (_) { /* the phone will just dim; not fatal */ }
}

// ---------------------------------------------------------------- test mode (?sim=1)

/** Synthetic body, only for verifying the link without standing in front of the phone. */
function simulateLoop() {
  ui.hint.textContent = 'Modo prueba: cuerpo simulado';
  ui.hint.classList.remove('hidden');
  const moves = MOVES.filter((m) => m !== 'handsup');
  let move = 0;
  let start = performance.now();

  const tick = () => {
    if (!running) return;
    const now = performance.now();
    let p = (now - start) / 900;
    if (p > 1.6) { start = now; move = (move + 1) % moves.length; p = 0; }
    const amp = p <= 1 ? Math.sin(Math.PI * p) : 0;
    const kind = moves[move];
    const body = syntheticBody(kind, amp);
    shipPose(body);
    draw(ui.canvas.getContext('2d'), ui.canvas, body);
    requestAnimationFrame(tick);
  };
  requestAnimationFrame(tick);
}

// ---------------------------------------------------------------- boot

const codeFromUrl = (params.get('c') || '').toUpperCase().slice(0, 4);
ui.code.value = codeFromUrl || (localStorage.getItem('salto.code') || '');

ui.connect.onclick = () => {
  const code = (ui.code.value || '').toUpperCase().replace(/[^A-Z0-9]/g, '').slice(0, 4);
  if (code.length < 4) { setStatus('Faltan caracteres del código', null); return; }
  ui.code.blur();
  connect(code);
};
ui.start.onclick = () => { ui.start.classList.add('hidden'); running = false; startSensing(); };
ui.code.addEventListener('keydown', (e) => { if (e.key === 'Enter') ui.connect.click(); });

if (codeFromUrl.length === 4) {
  // Came in from the QR: pair without the player touching anything.
  ui.panelText.textContent = 'Emparejando con la tele…';
  connect(codeFromUrl);
} else {
  setStatus('Poné el código que muestra la tele', 'wait');
}
