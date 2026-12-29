(() => {
  'use strict';

  const $ = (selector, context = document) => context.querySelector(selector);
  const $$ = (selector, context = document) => Array.from(context.querySelectorAll(selector));
  const reduceMotion = window.matchMedia('(prefers-reduced-motion: reduce)');
  const live = $('[data-live]');

  const announce = (message) => {
    if (!live) return;
    live.textContent = '';
    window.setTimeout(() => { live.textContent = message; }, 30);
  };

  /* ---------- Header, progress, active reel ---------- */

  const header = $('[data-header]');
  const progressBar = $('[data-progress]');
  const reelNow = $('[data-reel-now]');
  const navLinks = $$('[data-nav]');
  const reelSections = $$('main section[data-reel]');

  const updateScrollUI = () => {
    const y = window.scrollY || document.documentElement.scrollTop;
    if (header) header.classList.toggle('is-solid', y > 48);
    if (progressBar) {
      const max = document.documentElement.scrollHeight - window.innerHeight;
      const ratio = max > 0 ? Math.min(1, Math.max(0, y / max)) : 0;
      progressBar.style.transform = 'scaleX(' + ratio.toFixed(4) + ')';
    }
  };
  let scrollTicking = false;
  window.addEventListener('scroll', () => {
    if (scrollTicking) return;
    scrollTicking = true;
    window.requestAnimationFrame(() => { updateScrollUI(); scrollTicking = false; });
  }, { passive: true });
  updateScrollUI();

  const setActiveReel = (section) => {
    const number = section.dataset.reel || '1';
    if (reelNow) reelNow.textContent = 'REEL 0' + number + ' / 07';
    navLinks.forEach((link) => {
      const active = link.dataset.nav === section.id;
      link.classList.toggle('is-active', active);
      if (active) link.setAttribute('aria-current', 'true');
      else link.removeAttribute('aria-current');
    });
  };

  if ('IntersectionObserver' in window && reelSections.length) {
    const reelObserver = new IntersectionObserver((entries) => {
      entries.forEach((entry) => {
        if (entry.isIntersecting) setActiveReel(entry.target);
      });
    }, { rootMargin: '-42% 0px -52% 0px', threshold: 0 });
    reelSections.forEach((section) => reelObserver.observe(section));
  } else if (reelSections.length) {
    setActiveReel(reelSections[0]);
  }

  /* ---------- Scroll reveals ---------- */

  const revealItems = $$('[data-reveal]');
  if ('IntersectionObserver' in window && !reduceMotion.matches) {
    const revealObserver = new IntersectionObserver((entries, observer) => {
      entries.forEach((entry) => {
        if (entry.isIntersecting) {
          entry.target.classList.add('is-in');
          observer.unobserve(entry.target);
        }
      });
    }, { threshold: 0.1, rootMargin: '0px 0px -5% 0px' });
    revealItems.forEach((item) => revealObserver.observe(item));
  } else {
    revealItems.forEach((item) => item.classList.add('is-in'));
  }

  /* ---------- Mobile reel menu ---------- */

  const menuPanel = $('[data-menu-panel]');
  const menuOpen = $('[data-menu-open]');
  const menuClose = $('[data-menu-close]');
  let menuReturnFocus = null;

  const setMenu = (open) => {
    if (!menuPanel || !menuOpen) return;
    if (open) {
      menuReturnFocus = document.activeElement;
      menuPanel.hidden = false;
      menuOpen.setAttribute('aria-expanded', 'true');
      document.body.classList.add('menu-open');
      window.requestAnimationFrame(() => { if (menuClose) menuClose.focus(); });
    } else {
      menuPanel.hidden = true;
      menuOpen.setAttribute('aria-expanded', 'false');
      document.body.classList.remove('menu-open');
      if (menuReturnFocus && typeof menuReturnFocus.focus === 'function') menuReturnFocus.focus();
    }
  };

  if (menuPanel && menuOpen && menuClose) {
    menuOpen.addEventListener('click', () => setMenu(true));
    menuClose.addEventListener('click', () => setMenu(false));
    menuPanel.addEventListener('click', (event) => {
      const link = event.target.closest('a');
      if (link) setMenu(false);
    });
    document.addEventListener('keydown', (event) => {
      if (menuPanel.hidden) return;
      if (event.key === 'Escape') {
        event.preventDefault();
        setMenu(false);
        return;
      }
      if (event.key === 'Tab') {
        const focusable = $$('a[href], button:not([disabled])', menuPanel).filter((el) => el.offsetParent !== null);
        if (!focusable.length) return;
        const first = focusable[0];
        const last = focusable[focusable.length - 1];
        if (event.shiftKey && document.activeElement === first) {
          event.preventDefault();
          last.focus();
        } else if (!event.shiftKey && document.activeElement === last) {
          event.preventDefault();
          first.focus();
        }
      }
    });
    window.addEventListener('resize', () => {
      if (window.innerWidth > 1240 && !menuPanel.hidden) setMenu(false);
    });
  }

  /* ---------- Architecture tabs ---------- */

  const system = $('[data-system]');
  if (system) {
    const tabs = $$('[role="tab"]', system);
    const panels = $$('[role="tabpanel"]', system);
    const panelWrap = $('[data-panel-wrap]', system);

    const activateTab = (tab, options = {}) => {
      const { focus = true, scroll = false } = options;
      tabs.forEach((item) => {
        const selected = item === tab;
        item.classList.toggle('is-active', selected);
        item.setAttribute('aria-selected', String(selected));
        item.tabIndex = selected ? 0 : -1;
      });
      panels.forEach((panel) => {
        const show = panel.dataset.panel === tab.dataset.node;
        panel.hidden = !show;
        panel.classList.remove('is-entering');
        if (show) {
          void panel.offsetWidth;
          panel.classList.add('is-entering');
        }
      });
      if (focus) tab.focus();
      const name = $('.node__name', tab);
      const role = $('.node__role', tab);
      announce((name ? name.textContent : 'Layer') + '. ' + (role ? role.textContent : ''));
      if (scroll && panelWrap && window.matchMedia('(max-width: 980px)').matches) {
        window.setTimeout(() => {
          panelWrap.scrollIntoView({ behavior: reduceMotion.matches ? 'auto' : 'smooth', block: 'nearest' });
        }, 70);
      }
    };

    tabs.forEach((tab) => {
      tab.addEventListener('click', () => activateTab(tab, { focus: false, scroll: true }));
      tab.addEventListener('keydown', (event) => {
        const current = tabs.indexOf(tab);
        let next = null;
        if (event.key === 'ArrowDown' || event.key === 'ArrowRight') next = (current + 1) % tabs.length;
        else if (event.key === 'ArrowUp' || event.key === 'ArrowLeft') next = (current - 1 + tabs.length) % tabs.length;
        else if (event.key === 'Home') next = 0;
        else if (event.key === 'End') next = tabs.length - 1;
        if (next === null) return;
        event.preventDefault();
        activateTab(tabs[next]);
      });
    });
  }

  /* ---------- Copy commands ---------- */

  const legacyCopy = (text) => {
    const helper = document.createElement('textarea');
    helper.value = text;
    helper.setAttribute('readonly', '');
    helper.style.position = 'fixed';
    helper.style.top = '0';
    helper.style.left = '-9999px';
    document.body.appendChild(helper);
    helper.select();
    const ok = document.execCommand('copy');
    helper.remove();
    return ok;
  };

  const copyText = async (text) => {
    if (navigator.clipboard && window.isSecureContext) {
      try {
        await navigator.clipboard.writeText(text);
        return;
      } catch (error) {
        // Clipboard permission can be denied even on a secure origin; try the legacy path below.
      }
    }
    if (!legacyCopy(text)) throw new Error('Copy command was refused');
  };

  $$('[data-copy]').forEach((button) => {
    const defaultLabel = button.textContent.trim();
    const copiedLabel = button.dataset.copyLabel || 'Copied';
    const failLabel = button.dataset.copyFail || 'Copy failed — select below';
    let resetTimer = null;
    const paint = (label, isError, delay) => {
      button.textContent = label;
      button.classList.toggle('is-error', isError);
      window.clearTimeout(resetTimer);
      resetTimer = window.setTimeout(() => {
        button.textContent = defaultLabel;
        button.classList.remove('is-error');
      }, delay);
    };
    button.addEventListener('click', async () => {
      try {
        await copyText(button.dataset.copy || '');
        paint(copiedLabel, false, 2400);
        announce('Build command copied');
      } catch (error) {
        paint(failLabel, true, 3600);
        announce('Copy failed. Select the command in the terminal below instead.');
      }
    });
  });

  /* ---------- Hero parallax ---------- */

  const rose = $('[data-parallax]');
  const overture = $('.overture');
  if (rose && overture && !reduceMotion.matches && window.matchMedia('(hover: hover) and (pointer: fine)').matches) {
    let frame = null;
    let targetX = 0;
    let targetY = 0;
    overture.addEventListener('pointermove', (event) => {
      const rect = overture.getBoundingClientRect();
      targetX = ((event.clientX - rect.left) / rect.width - 0.5) * 2;
      targetY = ((event.clientY - rect.top) / rect.height - 0.5) * 2;
      if (frame !== null) return;
      frame = window.requestAnimationFrame(() => {
        rose.style.setProperty('--px', targetX.toFixed(3));
        rose.style.setProperty('--py', targetY.toFixed(3));
        frame = null;
      });
    });
    overture.addEventListener('pointerleave', () => {
      rose.style.setProperty('--px', '0');
      rose.style.setProperty('--py', '0');
    });
  }

  /* ---------- A local score, generated in the browser ---------- */

  class LocalScore {
    constructor() {
      this.ctx = null;
      this.master = null;
      this.reverb = null;
      this.noise = null;
      this.timer = null;
      this.stopTimer = null;
      this.step = 0;
      this.nextStepTime = 0;
      this.playing = false;
      this.tempo = 82;
      this.stepDuration = 60 / this.tempo / 2;
      this.totalSteps = 64;

      // Dm9 | Gm9 | Cmaj9 | Am9 | Bbmaj9 | Fmaj9 | Em7b5 | A7b9
      this.bars = [
        { root: 38, fifth: 45, chord: [62, 65, 69, 72, 76] },
        { root: 43, fifth: 50, chord: [55, 58, 62, 65, 69] },
        { root: 36, fifth: 43, chord: [60, 64, 67, 71, 74] },
        { root: 45, fifth: 52, chord: [57, 60, 64, 67, 71] },
        { root: 46, fifth: 41, chord: [58, 62, 65, 69, 72] },
        { root: 41, fifth: 48, chord: [53, 57, 60, 64, 67] },
        { root: 40, fifth: 47, chord: [52, 55, 58, 62] },
        { root: 45, fifth: 52, chord: [57, 61, 64, 67, 70] },
      ];
      // A sparse vibraphone line, original to this page.
      this.melody = new Map([
        [0, 74], [4, 77], [6, 76], [12, 72], [14, 69],
        [18, 74], [20, 72], [22, 69], [26, 67], [30, 65],
        [32, 67], [36, 72], [38, 76], [42, 74], [44, 72],
        [48, 70], [52, 69], [54, 65], [58, 64], [60, 61], [62, 64],
      ]);
    }

    midi(note) { return 440 * Math.pow(2, (note - 69) / 12); }

    build() {
      const Ctor = window.AudioContext || window.webkitAudioContext;
      if (!Ctor) throw new Error('Web Audio is not available');
      const ctx = new Ctor();
      this.ctx = ctx;

      const master = ctx.createGain();
      master.gain.value = 0.0001;
      const compressor = ctx.createDynamicsCompressor();
      compressor.threshold.value = -20;
      compressor.knee.value = 18;
      compressor.ratio.value = 3;
      compressor.attack.value = 0.02;
      compressor.release.value = 0.3;
      master.connect(compressor);
      compressor.connect(ctx.destination);
      this.master = master;

      // A small generated plate: exponentially decaying noise as an impulse response.
      const seconds = 2.4;
      const length = Math.floor(ctx.sampleRate * seconds);
      const impulse = ctx.createBuffer(2, length, ctx.sampleRate);
      for (let channel = 0; channel < 2; channel += 1) {
        const data = impulse.getChannelData(channel);
        for (let i = 0; i < length; i += 1) {
          const decay = Math.pow(1 - i / length, 2.7);
          data[i] = (Math.random() * 2 - 1) * decay;
        }
      }
      const convolver = ctx.createConvolver();
      convolver.buffer = impulse;
      const wet = ctx.createGain();
      wet.gain.value = 0.26;
      convolver.connect(wet);
      wet.connect(master);
      this.reverb = convolver;

      // One second of noise for brushes and shaker.
      const noiseLength = Math.floor(ctx.sampleRate * 1);
      const noise = ctx.createBuffer(1, noiseLength, ctx.sampleRate);
      const noiseData = noise.getChannelData(0);
      for (let i = 0; i < noiseLength; i += 1) noiseData[i] = Math.random() * 2 - 1;
      this.noise = noise;
    }

    route(node, pan = 0, wet = 0.25) {
      const ctx = this.ctx;
      const panner = ctx.createStereoPanner ? ctx.createStereoPanner() : null;
      if (panner) {
        panner.pan.value = pan;
        node.connect(panner);
        panner.connect(this.master);
        if (wet > 0) {
          const send = ctx.createGain();
          send.gain.value = wet;
          panner.connect(send);
          send.connect(this.reverb);
        }
      } else {
        node.connect(this.master);
        if (wet > 0) {
          const send = ctx.createGain();
          send.gain.value = wet;
          node.connect(send);
          send.connect(this.reverb);
        }
      }
    }

    electricPiano(freq, time, duration, gain, pan) {
      const ctx = this.ctx;
      const out = ctx.createGain();
      const filter = ctx.createBiquadFilter();
      filter.type = 'lowpass';
      filter.frequency.setValueAtTime(2200, time);
      filter.frequency.exponentialRampToValueAtTime(900, time + duration);
      filter.Q.value = 0.4;

      const fundamental = ctx.createOscillator();
      fundamental.type = 'triangle';
      fundamental.frequency.setValueAtTime(freq, time);
      const shimmer = ctx.createOscillator();
      shimmer.type = 'sine';
      shimmer.frequency.setValueAtTime(freq * 2.002, time);
      const shimmerGain = ctx.createGain();
      shimmerGain.gain.setValueAtTime(0.16, time);
      shimmerGain.gain.exponentialRampToValueAtTime(0.0001, time + duration * 0.6);

      out.gain.setValueAtTime(0.0001, time);
      out.gain.exponentialRampToValueAtTime(Math.max(0.0002, gain), time + 0.018);
      out.gain.exponentialRampToValueAtTime(0.0001, time + duration);

      fundamental.connect(filter);
      shimmer.connect(shimmerGain);
      shimmerGain.connect(filter);
      filter.connect(out);
      this.route(out, pan, 0.35);

      fundamental.start(time);
      shimmer.start(time);
      fundamental.stop(time + duration + 0.05);
      shimmer.stop(time + duration + 0.05);
    }

    bass(freq, time, duration, gain) {
      const ctx = this.ctx;
      const out = ctx.createGain();
      const filter = ctx.createBiquadFilter();
      filter.type = 'lowpass';
      filter.frequency.setValueAtTime(420, time);
      filter.frequency.exponentialRampToValueAtTime(180, time + duration);
      const osc = ctx.createOscillator();
      osc.type = 'sine';
      osc.frequency.setValueAtTime(freq, time);
      const warmth = ctx.createOscillator();
      warmth.type = 'triangle';
      warmth.frequency.setValueAtTime(freq, time);
      const warmthGain = ctx.createGain();
      warmthGain.gain.value = 0.18;
      out.gain.setValueAtTime(0.0001, time);
      out.gain.exponentialRampToValueAtTime(Math.max(0.0002, gain), time + 0.03);
      out.gain.exponentialRampToValueAtTime(gain * 0.72, time + 0.28);
      out.gain.exponentialRampToValueAtTime(0.0001, time + duration);
      osc.connect(filter);
      warmth.connect(warmthGain);
      warmthGain.connect(filter);
      filter.connect(out);
      this.route(out, -0.05, 0.06);
      osc.start(time);
      warmth.start(time);
      osc.stop(time + duration + 0.05);
      warmth.stop(time + duration + 0.05);
    }

    vibes(freq, time, duration, gain, pan) {
      const ctx = this.ctx;
      const out = ctx.createGain();
      const osc = ctx.createOscillator();
      osc.type = 'sine';
      osc.frequency.setValueAtTime(freq, time);
      const overtone = ctx.createOscillator();
      overtone.type = 'sine';
      overtone.frequency.setValueAtTime(freq * 4, time);
      const overtoneGain = ctx.createGain();
      overtoneGain.gain.setValueAtTime(0.12, time);
      overtoneGain.gain.exponentialRampToValueAtTime(0.0001, time + 0.42);
      out.gain.setValueAtTime(0.0001, time);
      out.gain.exponentialRampToValueAtTime(Math.max(0.0002, gain), time + 0.008);
      out.gain.exponentialRampToValueAtTime(0.0001, time + duration);
      osc.connect(out);
      overtone.connect(overtoneGain);
      overtoneGain.connect(out);
      this.route(out, pan, 0.6);
      osc.start(time);
      overtone.start(time);
      osc.stop(time + duration + 0.05);
      overtone.stop(time + duration + 0.05);
    }

    brush(time, gain, frequency, pan) {
      const ctx = this.ctx;
      const source = ctx.createBufferSource();
      source.buffer = this.noise;
      const filter = ctx.createBiquadFilter();
      filter.type = 'bandpass';
      filter.frequency.setValueAtTime(frequency, time);
      filter.Q.value = 0.8;
      const out = ctx.createGain();
      out.gain.setValueAtTime(0.0001, time);
      out.gain.exponentialRampToValueAtTime(Math.max(0.0002, gain), time + 0.008);
      out.gain.exponentialRampToValueAtTime(0.0001, time + 0.11);
      source.connect(filter);
      filter.connect(out);
      this.route(out, pan, 0.16);
      source.start(time, Math.random() * 0.5, 0.14);
    }

    scheduleStep(step, time) {
      const barIndex = Math.floor(step / 8) % this.bars.length;
      const beat = step % 8;
      const bar = this.bars[barIndex];

      // Electric-piano comping: downbeat, and-of-2, and-of-3, and-of-4.
      const comp = { 0: 1, 3: 0.56, 5: 0.74, 7: 0.52 };
      if (beat in comp) {
        const velocity = comp[beat];
        bar.chord.forEach((note, index) => {
          this.electricPiano(this.midi(note), time + index * 0.006, 1.55 + (beat === 0 ? 0.35 : 0), 0.047 * velocity, -0.32 + index * 0.16);
        });
      }

      // Bossa bass: root, fifth, root, fifth.
      if (beat === 0) this.bass(this.midi(bar.root), time, 0.62, 0.15);
      else if (beat === 3 || beat === 7) this.bass(this.midi(bar.fifth), time, 0.4, 0.105);
      else if (beat === 4) this.bass(this.midi(bar.root), time, 0.46, 0.12);

      // Soft shaker on every eighth, a rim on two and four.
      this.brush(time, beat % 2 === 0 ? 0.022 : 0.014, 6400, 0.25);
      if (beat === 2 || beat === 6) this.brush(time, 0.032, 1700, -0.22);

      const note = this.melody.get(step);
      if (note !== undefined) this.vibes(this.midi(note), time, 1.5, 0.1, 0.22);
    }

    schedule() {
      const ctx = this.ctx;
      if (!ctx || !this.playing) return;
      while (this.nextStepTime < ctx.currentTime + 0.16) {
        this.scheduleStep(this.step, this.nextStepTime);
        this.step = (this.step + 1) % this.totalSteps;
        this.nextStepTime += this.stepDuration;
      }
    }

    async start() {
      if (this.playing) return;
      if (!this.ctx) this.build();
      const ctx = this.ctx;
      window.clearTimeout(this.stopTimer);
      if (ctx.state === 'suspended') await ctx.resume();
      const now = ctx.currentTime;
      this.master.gain.cancelScheduledValues(now);
      this.master.gain.setValueAtTime(0.0001, now);
      this.master.gain.exponentialRampToValueAtTime(0.74, now + 1.1);
      this.step = 0;
      this.nextStepTime = now + 0.14;
      this.playing = true;
      this.schedule();
      this.timer = window.setInterval(() => this.schedule(), 45);
    }

    stop() {
      if (!this.playing) return;
      this.playing = false;
      window.clearInterval(this.timer);
      this.timer = null;
      const ctx = this.ctx;
      if (!ctx) return;
      const now = ctx.currentTime;
      this.master.gain.cancelScheduledValues(now);
      this.master.gain.setValueAtTime(Math.max(0.0001, this.master.gain.value), now);
      this.master.gain.exponentialRampToValueAtTime(0.0001, now + 0.38);
      this.stopTimer = window.setTimeout(() => {
        if (!this.playing && this.ctx && this.ctx.state === 'running') this.ctx.suspend().catch(() => {});
      }, 650);
    }
  }

  const scoreButton = $('[data-score]');
  if (scoreButton) {
    const scoreLabel = $('[data-score-label]', scoreButton);
    const score = new LocalScore();
    const paintScore = (on) => {
      scoreButton.setAttribute('aria-pressed', String(on));
      scoreButton.setAttribute('aria-label', on ? 'Pause the original score' : 'Play the original score');
      if (scoreLabel) scoreLabel.textContent = on ? 'Score on' : 'Score';
      document.body.classList.toggle('score-on', on);
    };
    scoreButton.addEventListener('click', async () => {
      if (score.playing) {
        score.stop();
        paintScore(false);
        announce('Score paused');
        return;
      }
      try {
        await score.start();
        paintScore(true);
        announce('Original score playing');
      } catch (error) {
        paintScore(false);
        scoreButton.disabled = true;
        announce('This browser could not start the score.');
      }
    });
  }

})();
