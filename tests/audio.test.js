import test from "node:test";
import assert from "node:assert/strict";
import { Sound } from "../src/audio.js";

test("flat stereo takes a direct path; EQ reserves headroom and returning to flat removes the limiter", () => {
  const connected = new Set();
  const source = {
    disconnect: () => connected.clear(),
    connect: (node) => connected.add(node),
  };
  const settings = { boost: 100, eq: [0, 0, 0, 0, 0, 0] };
  const sound = new Sound(null, settings);
  const parameter = () => ({
    setTargetAtTime(v) {
      this.value = v;
    },
  });
  const node = () => ({
    connect() {},
    gain: parameter(),
    frequency: {},
    Q: {},
    threshold: {},
    knee: {},
    ratio: {},
    attack: {},
    release: {},
  });
  const context = {
    currentTime: 0,
    destination: {},
    createBiquadFilter: node,
    createGain: node,
    createDynamicsCompressor: node,
    createWaveShaper: node,
  };
  sound.connect(context, source);
  assert.deepEqual([...connected], [context.destination]);
  settings.eq[1] = 6;
  sound.update();
  assert.deepEqual([...connected], [sound.filters[0]]);
  assert.ok(Math.abs(sound.gain.gain.value - 10 ** (-6 / 20)) < 1e-8);
  settings.eq[1] = 0;
  settings.boost = 200;
  sound.update();
  assert.equal(sound.gain.gain.value, 2);
  settings.boost = 100;
  sound.update();
  assert.deepEqual([...connected], [context.destination]);
});
