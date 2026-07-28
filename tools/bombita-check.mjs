/**
 * Drives BOMBITA from a terminal: picks the mode with body turns, starts with hands up, then
 * marches, turns and punches. Proves the maze's whole control scheme — walking on the spot,
 * turning the body, dropping bombs — arrives from raw landmarks through the TV's gesture engine.
 *
 *   adb -s <tv> forward tcp:8443 tcp:8443
 *   node tools/bombita-check.mjs <CODIGO> [segundos]
 */
import { syntheticBody, packPose, ESSENTIAL } from '../tv/src/main/assets/web/sim-body.js';

process.env.NODE_TLS_REJECT_UNAUTHORIZED = '0';
const code = (process.argv[2] || '').toUpperCase();
const seconds = Number(process.argv[3] || 26);
const HZ = 25;
const seen = { screens: new Set(), feedback: {}, score: 0 };

const socket = new WebSocket('wss://127.0.0.1:8443/ws');
socket.addEventListener('open', () =>
  socket.send(JSON.stringify({ t: 'hello', code, device: 'bombita-check', protocol: 3, player: 'ROBOT' })));
socket.addEventListener('message', (e) => {
  const msg = JSON.parse(e.data);
  if (msg.t === 'welcome') play();
  if (msg.t === 'state') { seen.screens.add(msg.screen); seen.score = Math.max(seen.score, msg.score || 0); }
  if (msg.t === 'fb') seen.feedback[msg.kind] = (seen.feedback[msg.kind] || 0) + 1;
});

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const ship = (kind, amp, phase) =>
  socket.send(JSON.stringify({ t: 'pose', ts: Math.round(performance.now()), lm: packPose(syntheticBody(kind, amp, phase)), idx: ESSENTIAL }));

async function hold(kind, ms, ampFn = () => 1) {
  const start = performance.now();
  while (performance.now() - start < ms) {
    const t = (performance.now() - start) / ms;
    ship(kind, ampFn(t), ((performance.now() - start) / 900) % 1);
    await sleep(1000 / HZ);
  }
}

async function play() {
  console.log('quieto (pose neutra)…');
  await hold('none', 1600, () => 0);
  console.log('giro el cuerpo para elegir BOMBITA…');
  await hold('turnright', 900);
  await hold('none', 700, () => 0);
  console.log('manos arriba para entrar y para arrancar…');
  await hold('handsup', 1400);
  await hold('none', 900, () => 0);
  await hold('handsup', 1400);
  await hold('none', 3600, () => 0); // cuenta regresiva

  console.log('marcho, doblo y pongo bombas…');
  const until = performance.now() + seconds * 1000;
  while (performance.now() < until) {
    await hold('march', 2600);
    await hold('punch', 500);
    await hold('march', 1800);
    await hold('turnright', 800);
    await hold('march', 2200);
    await hold('turnleft', 800);
  }
  console.log('\npantallas:', [...seen.screens].join(', '));
  console.log('feedback:', JSON.stringify(seen.feedback));
  console.log('puntaje:', seen.score);
  process.exit(seen.screens.has('playing') ? 0 : 1);
}
setTimeout(() => process.exit(1), (seconds + 30) * 1000);
