/**
 * Synthetic body used to exercise the browser link without standing in front of a phone.
 *
 * Shared on purpose: the page uses it for `?sim=1`, and tools/web-client-check.mjs uses the very
 * same code to verify the TV end from a terminal, so the test and the app cannot drift apart.
 */

export const LANDMARKS = 33;

export const MOVES = ['jump', 'duck', 'left', 'right', 'punch', 'leg', 'handsup'];

/** @param kind one of MOVES, @param amp 0..1 how far into the move the body is. */
export function syntheticBody(kind, amp) {
  const lift = kind === 'jump' ? amp * 0.16 : 0;
  const crouch = kind === 'duck' ? amp : 0;
  const lean = kind === 'left' ? -amp : (kind === 'right' ? amp : 0);
  const punch = kind === 'punch' ? amp : 0;
  const leg = kind === 'leg' ? amp : 0;
  const handsUp = kind === 'handsup' && amp > 0.2;

  const cx = 0.5 + lean * 0.14;
  const headY = 0.22 + crouch * 0.15 - lift;
  const shY = 0.35 + crouch * 0.13 - lift;
  const hipY = 0.55 + crouch * 0.10 - lift;
  const kneeY = 0.72 - lift;
  const ankY = 0.90 - lift;
  const torso = hipY - shY;
  const at = (x, y) => ({ x, y, z: 0, visibility: 1 });
  const b = new Array(LANDMARKS).fill(null).map(() => at(cx, hipY));

  b[0] = at(cx, headY);
  b[11] = at(cx - 0.085, shY);
  b[12] = at(cx + 0.085, shY);
  b[23] = at(cx - 0.058, hipY);
  b[24] = at(cx + 0.058, hipY);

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

  b[25] = at(cx - 0.058, kneeY - leg * 0.06);
  b[26] = at(cx + 0.058, kneeY);
  b[27] = at(cx - 0.058, ankY - leg * 0.11);
  b[28] = at(cx + 0.058, ankY);
  b[31] = at(cx - 0.028, ankY - leg * 0.11 + 0.016);
  b[32] = at(cx + 0.088, ankY + 0.016);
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
