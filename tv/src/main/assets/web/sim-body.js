/**
 * Synthetic body used to exercise the browser link without standing in front of a phone.
 *
 * Shared on purpose: the page uses it for `?sim=1`, and tools/web-client-check.mjs uses the very
 * same code to verify the TV end from a terminal, so the test and the app cannot drift apart.
 */

export const LANDMARKS = 33;

export const MOVES = ['jump', 'duck', 'left', 'right', 'punch', 'leg', 'handsup'];

/** Extra shapes the maze needs: marching on the spot and turning the whole body. */
export const MAZE_MOVES = ['march', 'turnleft', 'turnright'];

/** @param kind one of MOVES, @param amp 0..1 how far into the move the body is. */
export function syntheticBody(kind, amp, phase = 0) {
  const lift = kind === 'jump' ? amp * 0.16 : 0;
  // Turning narrows the shoulders and slides the nose, exactly like a real body does to a camera.
  const yaw = kind === 'turnleft' ? -amp : (kind === 'turnright' ? amp : 0);
  const marching = kind === 'march';
  const crouch = kind === 'duck' ? amp : 0;
  const lean = kind === 'left' ? -amp : (kind === 'right' ? amp : 0);
  const punch = kind === 'punch' ? amp : 0;
  const leg = kind === 'leg' ? amp : 0;
  const handsUp = kind === 'handsup' && amp > 0.2;

  const cx = 0.5 + lean * 0.14;
  const squash = 1 - 0.55 * Math.abs(yaw);
  const headY = 0.22 + crouch * 0.15 - lift;
  const shY = 0.35 + crouch * 0.13 - lift;
  const hipY = 0.55 + crouch * 0.10 - lift;
  const kneeY = 0.72 - lift;
  const ankY = 0.90 - lift;
  const torso = hipY - shY;
  const at = (x, y) => ({ x, y, z: 0, visibility: 1 });
  const b = new Array(LANDMARKS).fill(null).map(() => at(cx, hipY));

  b[0] = at(cx + yaw * 0.077, headY);
  b[11] = at(cx - 0.085 * squash, shY);
  b[12] = at(cx + 0.085 * squash, shY);
  b[23] = at(cx - 0.058 * squash, hipY);
  b[24] = at(cx + 0.058 * squash, hipY);

  for (const [sh, el, wr, side] of [[11, 13, 15, -1], [12, 14, 16, 1]]) {
    const sx = b[sh].x;
    let ex, ey, wx, wy;
    if (handsUp) {
      ex = sx + side * 0.055; ey = shY - torso * 0.35;
      wx = sx + side * 0.070; wy = shY - torso * 0.80;
    } else {
      const hangE = [sx + side * 0.03, shY + torso * 0.55];
      const hangW = [sx + side * 0.04, shY + torso * 1.10];
      const outE = [sx + side * 0.10, shY];
      const outW = [sx + side * 0.20, shY];
      ex = hangE[0] + (outE[0] - hangE[0]) * punch;
      ey = hangE[1] + (outE[1] - hangE[1]) * punch;
      wx = hangW[0] + (outW[0] - hangW[0]) * punch;
      wy = hangW[1] + (outW[1] - hangW[1]) * punch;
    }
    b[el] = at(ex, ey);
    b[wr] = at(wx, wy);
  }

  // Marching: the ankles take turns being the high one, which is what the engine looks for.
  const swing = marching ? Math.sin(2 * Math.PI * phase) : 0;
  const stepL = Math.max(0, swing) * 0.055;
  const stepR = Math.max(0, -swing) * 0.055;
  b[25] = at(cx - 0.058, kneeY - leg * 0.06 - stepL * 0.5);
  b[26] = at(cx + 0.058, kneeY - stepR * 0.5);
  b[27] = at(cx - 0.058, ankY - leg * 0.11 - stepL);
  b[28] = at(cx + 0.058, ankY - stepR);
  b[31] = at(cx - 0.028, ankY - leg * 0.11 - stepL + 0.016);
  b[32] = at(cx + 0.088, ankY - stepR + 0.016);

  // Handed back in raw camera space, the way MediaPipe reports a real body: packPose mirrors it.
  // Without this the test rig would be mirrored twice and left and right would swap.
  for (const point of b) point.x = 1 - point.x;
  return b;
}

/**
 * The points the game actually reads — head, arms, hips, legs, feet. Mirrors
 * com.salto.core.PoseCodec.ESSENTIAL. Eyes, ears, mouth, knuckles and heels are never looked at,
 * and leaving them out cuts what the phone has to encode and push by more than half. On a modest
 * phone that is the difference between the control feeling immediate and feeling like a delay.
 */
export const ESSENTIAL = [0, 11, 12, 13, 14, 15, 16, 23, 24, 25, 26, 27, 28, 31, 32];

/** Packs landmarks the way com.salto.core.PoseCodec expects: x, y, visibility, x mirrored. */
export function packPose(pose, indices = ESSENTIAL) {
  const lm = new Array(indices.length * 3);
  const round = (v, f) => Math.round(v * f) / f;
  for (let i = 0; i < indices.length; i++) {
    const p = pose[indices[i]];
    if (!p) { lm[i * 3] = 0; lm[i * 3 + 1] = 0; lm[i * 3 + 2] = 0; continue; }
    lm[i * 3] = round(1 - p.x, 1000);
    lm[i * 3 + 1] = round(p.y, 1000);
    lm[i * 3 + 2] = round(p.visibility === undefined ? 1 : p.visibility, 100);
  }
  return lm;
}
