// Hold-to-talk speech recognition using webkitSpeechRecognition (iOS Safari 14.5+), with partials.
// The phone does recognition; only the text reaches the hub (plan 6.4).

export function speechSupported() {
  return typeof window !== "undefined" && !!(window.SpeechRecognition || window.webkitSpeechRecognition);
}

export class HoldToTalk {
  constructor({ locale = "en-US", onPartial = () => {}, onFinal = () => {}, onError = () => {}, finalWaitMs = 1500 } = {}) {
    this.locale = locale;
    this.onPartial = onPartial;
    this.onFinal = onFinal;
    this.onError = onError;
    this.finalWaitMs = finalWaitMs;
    this.rec = null;
    this.text = "";
    this.active = false;
    this._finished = false;
    this._timer = null;
  }

  start() {
    const SR = window.SpeechRecognition || window.webkitSpeechRecognition;
    if (!SR) { this.onError("unsupported"); return false; }
    this.cancel();
    const rec = new SR();
    rec.lang = this.locale;
    rec.interimResults = true;
    rec.continuous = true;
    rec.maxAlternatives = 1;
    this.rec = rec;
    this.text = "";
    this.active = true;
    this._finished = false;
    rec.onresult = (ev) => {
      let finalText = "", interim = "";
      for (let i = 0; i < ev.results.length; i++) {
        const r = ev.results[i];
        if (r.isFinal) finalText += r[0].transcript;
        else interim += r[0].transcript;
      }
      this.text = (finalText + interim).trim();
      this.onPartial(this.text);
    };
    rec.onerror = (ev) => {
      const code = ev && ev.error ? ev.error : "error";
      if (code === "aborted" || code === "no-speech") return; // treated as an empty result on end
      this.onError(code);
    };
    rec.onend = () => this._finish();
    try { rec.start(); } catch (e) { this.active = false; this.onError("start_failed"); return false; }
    return true;
  }

  // Finger released: stop listening and deliver the final text once the engine settles.
  stop() {
    if (!this.rec || !this.active) return;
    this.active = false;
    try { this.rec.stop(); } catch { /* ignore */ }
    clearTimeout(this._timer);
    this._timer = setTimeout(() => this._finish(), this.finalWaitMs); // 8.2: partial taken as final
  }

  cancel() {
    clearTimeout(this._timer);
    if (this.rec) {
      this._finished = true;
      try { this.rec.abort(); } catch { /* ignore */ }
    }
    this.rec = null;
    this.active = false;
  }

  _finish() {
    if (this._finished) return;
    this._finished = true;
    clearTimeout(this._timer);
    this.active = false;
    this.rec = null;
    this.onFinal(this.text.trim());
  }
}
