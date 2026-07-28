/**
 * Checks the browser link end to end without a browser.
 *
 * Speaks the exact protocol the page speaks — pairing code, packed landmarks, nothing else — so it
 * proves the chain the phone depends on: WSS to the TV, the TV detecting moves from raw landmarks
 * with the shared Kotlin engine, the game judging them, and feedback coming back.
 *
 *   adb -s <tv> forward tcp:8443 tcp:8443
 *   node tools/web-client-check.mjs <CODIGO> [host] [puerto]
 *
 * Needs Node 22+ (built-in WebSocket). The TV's certificate is self-signed by design, hence
 * NODE_TLS_REJECT_UNAUTHORIZED=0 below.
 */

import { syntheticBody, packPose, ESSENTIAL, MOVES } from '../tv/src/main/assets/web/sim-body.js';

process.env.NODE_TLS_REJECT_UNAUTHORIZED = '0';

const code = (process.argv[2] || '').toUpperCase();
const host = process.argv[3] || '127.0.0.1';
const port = process.argv[4] || '8443';
if (code.length !== 4) {
  console.error('uso: node tools/web-client-check.mjs <CODIGO> [host] [puerto]');
  process.exit(2);
}

const POSE_HZ = 25;
const report = {
  paired: false, tv: '', screens: new Set(), feedback: {}, maxScore: 0, poseFrames: 0, bytes: 0,
};

const socket = new WebSocket(`wss://${host}:${port}/ws`);

socket.addEventListener('open', () => {
  send({ t: 'hello', code, device: 'checker (web)', protocol: 3 });
});

socket.addEventListener('message', (event) => {
  let msg;
  try { msg = JSON.parse(event.data); } catch { return; }
  switch (msg.t) {
    case 'welcome':
      report.paired = true;
      report.tv = msg.tv || '';
      console.log(`emparejado con «${report.tv}»`);
      play();
      break;
    case 'reject':
      console.error('rechazado:', msg.reason);
      process.exit(1);
      break;
    case 'state':
      report.screens.add(msg.screen);
      report.maxScore = Math.max(report.maxScore, msg.score || 0);
      break;
    case 'fb':
      report.feedback[msg.kind] = (report.feedback[msg.kind] || 0) + 1;
      console.log(`  feedback: ${msg.kind} ${msg.text || ''} ${msg.points || ''}`);
      break;
    case 'ping':
      send({ t: 'pong', ts: msg.ts });
      break;
  }
});

socket.addEventListener('error', (e) => {
  console.error('error de socket:', e.message || e.type);
  process.exit(1);
});
socket.addEventListener('close', () => finish());

function send(obj) {
  const text = JSON.stringify(obj);
  report.bytes += text.length;
  if (socket.readyState === WebSocket.OPEN) socket.send(text);
}

function shipPose(kind, amp) {
  send({ t: 'pose', ts: Math.round(performance.now()), lm: packPose(syntheticBody(kind, amp)), idx: ESSENTIAL });
  report.poseFrames++;
}

/**
 * Stands still, raises both hands to start the game (the TV has to *detect* that from landmarks),
 * then cycles through every move so the game has something to judge.
 */
async function play() {
  const frame = 1000 / POSE_HZ;
  const hold = async (kind, ms) => {
    const start = performance.now();
    while (performance.now() - start < ms) {
      const p = (performance.now() - start) / ms;
      shipPose(kind, kind === 'none' ? 0 : Math.sin(Math.PI * Math.min(1, p * 1.4)));
      await sleep(frame);
    }
  };

  console.log('quieto, dejando que la tele aprenda la pose neutra…');
  await hold('none', 1500);

  console.log('manos arriba para arrancar…');
  await hold('handsup', 1600);
  await hold('none', 800);

  console.log('haciendo movimientos:', MOVES.filter((m) => m !== 'handsup').join(', '));
  const moves = MOVES.filter((m) => m !== 'handsup');
  for (let round = 0; round < 6; round++) {
    for (const move of moves) {
      await hold(move, 700);
      await hold('none', 500);
    }
    if (report.screens.has('over')) break;
  }
  finish();
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

let finished = false;
function finish() {
  if (finished) return;
  finished = true;
  const kb = (report.bytes / 1024).toFixed(0);
  console.log('\n--- resultado ---');
  console.log(`emparejado:        ${report.paired ? 'sí' : 'NO'}`);
  console.log(`pantallas vistas:  ${[...report.screens].join(', ') || '(ninguna)'}`);
  console.log(`arrancó por gesto: ${report.screens.has('countdown') || report.screens.has('playing') ? 'sí' : 'NO'}`);
  console.log(`feedback recibido: ${JSON.stringify(report.feedback)}`);
  console.log(`puntaje máximo:    ${report.maxScore}`);
  console.log(`cuadros enviados:  ${report.poseFrames} (${kb} kB)`);

  const ok = report.paired &&
    (report.screens.has('countdown') || report.screens.has('playing')) &&
    Object.keys(report.feedback).length > 0;
  console.log(ok ? '\nOK: el navegador puede jugar' : '\nFALLA: ver arriba');
  try { socket.close(); } catch {}
  process.exit(ok ? 0 : 1);
}

setTimeout(() => { console.error('se agotó el tiempo'); finish(); }, 90_000);
