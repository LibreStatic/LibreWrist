// The field of clocks, watches, hearts and heartbeats that floats behind the app's setup
// (ui/components/TimeBackdrop.kt), drawn on a canvas. In the app it slides with the wizard's steps;
// here it follows the scroll, nearer motifs further. A "backdrop-burst" event pushes it outwards.
(() => {
  const canvas = document.getElementById("backdrop");
  const context = canvas.getContext("2d");
  const stillness = matchMedia("(prefers-reduced-motion: reduce)");
  const TAU = Math.PI * 2;
  const SPAN = 1.5; // viewport heights the field covers, so motifs can wait off-screen
  const TRAVEL = 0.45; // viewport heights the nearest motifs move per screen scrolled
  const MOTIFS = ["clock", "watch", "hourglass", "heart", "alarm", "stopwatch", "pulse", "calendar", "moon", "timer"];
  const PULSE = [[0, 0], [0.22, 0], [0.3, 0.2], [0.36, 0], [0.42, -0.25], [0.5, 1], [0.58, -0.6], [0.64, 0], [0.74, 0.28], [0.82, 0], [1, 0]];

  // Every shape fits the unit square.
  function scalloped(lobes, depth) {
    const path = new Path2D();
    for (let i = 0; i <= 120; i++) {
      const angle = i / 120 * TAU;
      const radius = 0.5 / (1 + depth) * (1 + depth * Math.cos(lobes * angle));
      path.lineTo(0.5 + radius * Math.cos(angle), 0.5 + radius * Math.sin(angle));
    }
    return path;
  }
  function scaled(data, factor) {
    const path = new Path2D();
    path.addPath(new Path2D(data), new DOMMatrix([factor, 0, 0, factor, 0, 0]));
    return path;
  }
  const FACES = [[12, 0.045], [1, 0], [9, 0.055], [8, 0.08], [6, 0.07], [4, 0.1], [7, 0.06], [10, 0.09]].map(([n, k]) => scalloped(n, k));
  const BELL = scalloped(8, 0.09);
  const TRIANGLE = scaled("M50 12Q56 12 60 19L91 74Q98 88 83 88H17Q2 88 9 74L40 19Q44 12 50 12Z", 0.01);
  const HEART = scaled("M13.35 20.13c-.76.69-1.93.69-2.69-.01l-.11-.1C5.3 15.27 1.87 12.16 2 8.28c.06-1.7.93-3.33 2.34-4.29 2.64-1.8 5.9-.96 7.66 1.1 1.76-2.06 5.02-2.91 7.66-1.1 1.41.96 2.28 2.59 2.34 4.29.14 3.88-3.3 6.99-8.55 11.76l-.1.09z", 1 / 24);
  const MOON = scaled("M62 10A42 42 0 1 0 91 60A34 34 0 0 1 62 10Z", 0.01);

  let width, height, fills, marks, floaters = [];
  let scroll = null, speed = 0, burst = 0, burstSpeed = 0, time = 0, last = 0, skipped = false;

  function shuffled(list) {
    const result = [...list];
    for (let i = result.length - 1; i > 0; i--) {
      const j = Math.floor(Math.random() * (i + 1));
      [result[i], result[j]] = [result[j], result[i]];
    }
    return result;
  }

  function populate(count) {
    const deck = [...shuffled(MOTIFS), ...shuffled(MOTIFS)];
    const columns = shuffled(Array.from({ length: count }, (_, i) => i));
    floaters = Array.from({ length: count }, (_, i) => {
      const depth = 0.4 + Math.random() * 0.6;
      return {
        motif: deck[i],
        face: FACES[Math.floor(Math.random() * FACES.length)],
        role: Math.floor(Math.random() * 3),
        // Jittered along both axes so that the motifs do not pile up.
        x: (columns[i] + 0.2 + Math.random() * 0.6) / count,
        y: (i + 0.2 + Math.random() * 0.6) / count * SPAN,
        side: 36 + 104 * depth,
        depth,
        spin: (4 + Math.random() * 10) * (Math.random() < 0.5 ? 1 : -1),
        phase: Math.random() * TAU,
        wobble: 10 + Math.random() * 18,
      };
    });
  }

  function measure() {
    const ratio = Math.min(devicePixelRatio, 2);
    width = canvas.clientWidth;
    height = canvas.clientHeight;
    canvas.width = width * ratio;
    canvas.height = height * ratio;
    context.setTransform(ratio, 0, 0, ratio, 0, 0);
    context.lineCap = context.lineJoin = "round";
    const count = width >= 840 ? 15 : width >= 600 ? 11 : 7;
    if (floaters.length !== count) populate(count);
    if (stillness.matches) draw();
  }

  function readColors() {
    const style = getComputedStyle(document.documentElement);
    fills = ["--primary-box", "--second-box", "--rose-box"].map((name) => style.getPropertyValue(name));
    marks = ["--primary", "--second", "--rose"].map((name) => style.getPropertyValue(name));
    if (stillness.matches) draw();
  }

  function fill(path, side, x = 0, y = 0) {
    context.save();
    context.translate(x, y);
    context.scale(side, side);
    context.fill(path);
    context.restore();
  }

  function line(x1, y1, x2, y2, thickness) {
    context.lineWidth = Math.max(thickness, 2);
    context.beginPath();
    context.moveTo(x1, y1);
    context.lineTo(x2, y2);
    context.stroke();
  }

  function dot(x, y, radius) {
    context.beginPath();
    context.arc(x, y, radius, 0, TAU);
    context.fill();
  }

  function turn(side, angle) {
    context.translate(side / 2, side / 2);
    context.rotate(angle);
    context.translate(-side / 2, -side / 2);
  }

  // Real time, upright whatever way the motif is turned.
  function hands(side, length, alpha, mark, turned) {
    const now = new Date();
    const minutes = now.getHours() * 60 + now.getMinutes() + now.getSeconds() / 60;
    const c = side / 2;
    context.globalAlpha = alpha * 1.4;
    context.strokeStyle = context.fillStyle = mark;
    for (const [turns, reach] of [[minutes / 720, 0.6], [minutes / 60, 1]]) {
      const angle = turns * TAU - Math.PI / 2 - turned;
      line(c, c, c + Math.cos(angle) * length * reach, c + Math.sin(angle) * length * reach, length * 0.12);
    }
    dot(c, c, Math.max(length * 0.12, 2));
  }

  const bump = (t, at) => Math.abs(t - at) > 0.12 ? 0 : Math.cos((t - at) / 0.12 * Math.PI / 2);

  const painters = {
    clock({ face }, side, alpha, mark, turned) {
      fill(face, side);
      hands(side, side * 0.36, alpha, mark, turned);
    },
    watch({ face }, side, alpha, mark, turned) {
      context.beginPath();
      context.roundRect(side * 0.33, 0, side * 0.34, side, side * 0.17);
      context.fill();
      fill(face, side * 0.62, side * 0.19, side * 0.19);
      hands(side, side * 0.21, alpha, mark, turned);
    },
    hourglass(_, side) {
      // Tip to tip: the triangle's own tip sits an eighth below the top of its square.
      fill(TRIANGLE, side * 0.6, side * 0.2, side * 0.43);
      turn(side, Math.PI);
      fill(TRIANGLE, side * 0.6, side * 0.2, side * 0.43);
    },
    heart({ phase }, side) {
      const beat = (time + phase) % 1.6;
      const size = side * 0.9 * (1 + 0.08 * (bump(beat, 0) + 0.7 * bump(beat, 0.28)));
      fill(HEART, size, (side - size) / 2, (side - size) / 2);
    },
    alarm({ phase }, side, alpha, mark, turned) {
      const ring = (time * 0.5 + phase) % 3;
      const shiver = ring < 0.6 ? Math.sin(ring * 60) * 0.1 * (1 - ring / 0.6) : 0;
      turn(side, shiver);
      fill(BELL, side);
      hands(side, side * 0.28, alpha, mark, turned + shiver);
    },
    stopwatch({ phase }, side, alpha, mark) {
      const cy = side * 0.56, reach = side * 0.28;
      context.beginPath();
      context.roundRect(side * 0.42, side * 0.04, side * 0.16, side * 0.12, side * 0.04);
      context.fill();
      dot(side / 2, cy, side * 0.39);
      const angle = (time / 8 + phase) * TAU;
      context.globalAlpha = alpha * 1.5;
      context.strokeStyle = mark;
      line(side / 2, cy, side / 2 + Math.cos(angle) * reach, cy + Math.sin(angle) * reach, side * 0.05);
    },
    pulse(_, side, alpha, mark) {
      context.globalAlpha = alpha * 1.5;
      context.strokeStyle = mark;
      context.lineWidth = Math.max(side * 0.06, 2);
      context.beginPath();
      for (const [x, y] of PULSE) context.lineTo(x * side, side / 2 - y * side * 0.36);
      context.stroke();
    },
    calendar(_, side, alpha, mark) {
      context.beginPath();
      context.roundRect(side * 0.1, side * 0.16, side * 0.8, side * 0.72, side * 0.14);
      context.fill();
      context.globalAlpha = alpha * 1.5;
      context.strokeStyle = context.fillStyle = mark;
      for (const x of [0.32, 0.68]) line(side * x, side * 0.08, side * x, side * 0.26, side * 0.05);
      for (let i = 0; i < 6; i++) dot(side * (0.3 + i % 3 * 0.2), side * (0.52 + Math.floor(i / 3) * 0.18), side * 0.045);
    },
    moon(_, side, alpha, mark) {
      fill(MOON, side);
      context.globalAlpha = alpha * 1.3;
      context.fillStyle = mark;
      dot(side * 0.84, side * 0.26, side * 0.04);
    },
    timer({ phase }, side, alpha, mark, turned, color) {
      const c = side / 2, left = 1 - (time / 20 + phase) % 1;
      context.strokeStyle = color;
      context.lineWidth = side * 0.12;
      context.beginPath();
      context.arc(c, c, side * 0.36, 0, TAU);
      context.stroke();
      context.globalAlpha = alpha * 1.3;
      context.strokeStyle = mark;
      context.lineWidth = side * 0.07;
      context.beginPath();
      context.arc(c, c, side * 0.36, -Math.PI / 2, -Math.PI / 2 + TAU * left);
      context.stroke();
    },
  };

  function draw() {
    if (!fills || !width) return;
    context.clearRect(0, 0, width, height);
    const travel = stillness.matches ? 0 : scroll ?? 0;
    for (const floater of floaters) {
      const { depth, phase, side, spin, wobble } = floater;
      const along = ((floater.y - travel * TRAVEL * depth) % SPAN + SPAN) % SPAN;
      let x = floater.x * width + Math.sin(time * 0.3 + phase) * wobble;
      let y = (along - (SPAN - 1) / 2) * height + Math.cos(time * 0.23 + phase * 1.3) * wobble;
      const dx = x - width / 2, dy = y - height / 2, distance = Math.max(Math.hypot(dx, dy), 1);
      x += dx / distance * burst * 36 * depth;
      y += dy / distance * burst * 36 * depth;
      const angle = phase + (time * spin + travel * 70 * depth * Math.sign(spin)) * Math.PI / 180;
      const alpha = 0.3 + 0.3 * depth;
      context.save();
      context.translate(x, y);
      context.scale(1 + 0.15 * burst, 1 + 0.15 * burst);
      context.rotate(angle);
      context.translate(-side / 2, -side / 2);
      context.globalAlpha = alpha;
      context.fillStyle = fills[floater.role];
      painters[floater.motif](floater, side, alpha * 0.4, marks[floater.role], angle, fills[floater.role]);
      context.restore();
    }
  }

  function frame(now) {
    if (stillness.matches) return;
    requestAnimationFrame(frame);
    const target = scrollY / height;
    scroll ??= target;
    // The drift is slow, so half the frames are enough until something moves faster.
    const busy = Math.abs(target - scroll) > 0.001 || Math.abs(burst) > 0.002 || Math.abs(burstSpeed) > 0.01;
    skipped = !busy && !skipped;
    if (skipped) return;
    const step = Math.min((now - last) / 1000, 0.05);
    last = now;
    time += step;
    // Two springs, solved in small steps: the scroll settles, the burst overshoots.
    for (let i = 0; i < 4; i++) {
      const dt = step / 4;
      speed += ((target - scroll) * 200 - speed * 25) * dt;
      scroll += speed * dt;
      burstSpeed += (-burst * 200 - burstSpeed * 12.7) * dt;
      burst += burstSpeed * dt;
    }
    draw();
  }

  function start() {
    draw();
    last = performance.now();
    requestAnimationFrame(frame);
  }

  readColors();
  measure();
  start();
  new ResizeObserver(measure).observe(canvas);
  matchMedia("(prefers-color-scheme: dark)").addEventListener("change", readColors);
  stillness.addEventListener("change", start);
  addEventListener("backdrop-burst", () => { if (!stillness.matches) burstSpeed = 14; });
})();
