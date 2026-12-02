export const bands = [60, 150, 400, 1000, 3000, 10000];
export const isIOS =
  /iPhone|iPad|iPod/.test(navigator.userAgent) ||
  (navigator.platform === "MacIntel" && navigator.maxTouchPoints > 1);
// One persistent graph: replacing the media source retains EQ and limiter state.
export class Sound {
  constructor(media, settings) {
    this.media = media;
    this.settings = settings;
    // WebKit can suspend an AudioContext as soon as the page is backgrounded.
    // Once a media element is attached to the graph it cannot be detached.
    this.direct = isIOS && !settings.iosForegroundEffects;
  }
  async ready() {
    if (isIOS && navigator.audioSession) {
      try {
        navigator.audioSession.type = "playback";
      } catch {}
    }
    if (this.direct) return;
    if (!this.context) {
      const Ctx = window.AudioContext || window.webkitAudioContext;
      if (!Ctx) return;
      const context = new Ctx();
      this.connect(context, context.createMediaElementSource(this.media));
    }
    if (this.context.state !== "running") await this.context.resume();
  }
  connect(context, source) {
    this.context = context;
    this.source = source;
    let tail;
    this.filters = bands.map((hz) => {
      const f = this.context.createBiquadFilter();
      f.type = "peaking";
      f.frequency.value = hz;
      f.Q.value = 1;
      tail?.connect(f);
      tail = f;
      return f;
    });
    this.gain = this.context.createGain();
    tail.connect(this.gain);
    const limiter = this.context.createDynamicsCompressor();
    // A 0 dB threshold avoids Web Audio's automatic make-up gain below
    // the knee. The final soft ceiling still reserves peak headroom.
    limiter.threshold.value = 0;
    limiter.knee.value = 0;
    limiter.ratio.value = 20;
    limiter.attack.value = 0.002;
    limiter.release.value = 0.12;
    const ceiling = this.context.createWaveShaper();
    const curve = new Float32Array(4097);
    for (let i = 0; i < curve.length; i++) {
      const x = (i / (curve.length - 1)) * 2 - 1,
        a = Math.abs(x);
      curve[i] =
        Math.sign(x) * (a < 0.8 ? a : 0.8 + 0.14 * Math.tanh((a - 0.8) / 0.14));
    }
    ceiling.curve = curve;
    ceiling.oversample = "4x";
    this.gain.connect(limiter);
    limiter.connect(ceiling);
    ceiling.connect(this.context.destination);
    this.update();
  }
  update() {
    if (!this.gain) return;
    const now = this.context.currentTime;
    const active =
      this.settings.boost !== 100 || this.settings.eq.some((db) => db !== 0);
    if (this.active !== active) {
      this.source.disconnect();
      this.source.connect(active ? this.filters[0] : this.context.destination);
      this.active = active;
    }
    this.filters.forEach((f, i) =>
      f.gain.setTargetAtTime(this.settings.eq[i], now, 0.035),
    );
    const headroom = Math.max(0, ...this.settings.eq);
    this.gain.gain.setTargetAtTime(
      (this.settings.boost / 100) * 10 ** (-headroom / 20),
      now,
      0.035,
    );
  }
}
