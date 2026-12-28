// App Android: controles de toque na tela para o P1 e ponte com o Android, que lê os controles
// de videogame Bluetooth e os celulares que entram como controle por Bluetooth (android/).
// Só roda dentro do app (o Android cria window.FifiNative); no navegador não faz nada.
(function () {
  const N = window.FifiNative;
  if (!N) return;
  document.documentElement.classList.add('app');

  // ---------- chamadas do Android ----------
  window.FifiExt = {
    input: (p, bits) => Input.feed('Nat', p, bits), // botões de um controle ou celular Bluetooth
    slot: (p, name) => Input.nativeSlot(p, name),   // entrou (nome) ou saiu (null) no jogador p
    // botão voltar do celular: funciona como ESC (pausa, volta nos menus)
    back() {
      window.dispatchEvent(new KeyboardEvent('keydown', { code: 'Escape', key: 'Escape' }));
      setTimeout(() => window.dispatchEvent(new KeyboardEvent('keyup', { code: 'Escape', key: 'Escape' })), 60);
    }
  };
  try { N.btHostStart(); } catch (e) { /* sem Bluetooth */ }

  // ---------- controles de toque (P1) ----------
  const BTNS = Input.BTNS; // cima, baixo, esq, dir, soco, chute, poder, super, start
  const bit = b => 1 << BTNS.indexOf(b);
  const box = document.createElement('div');
  box.id = 'touch';
  box.innerHTML =
    '<div class="t-dpad"><i class="up"></i><i class="down"></i><i class="left"></i><i class="right"></i></div>' +
    '<div class="t-btns"><b class="x" data-b="super">X<small>SUPER</small></b><b class="y" data-b="punch">Y<small>SOCO</small></b>' +
    '<b class="a" data-b="power">A<small>PODER</small></b><b class="b" data-b="kick">B<small>CHUTE</small></b></div>' +
    '<b class="t-start" data-b="start">START</b>';
  document.body.appendChild(box);
  const dpad = box.querySelector('.t-dpad');

  const ptrs = new Map(); // pointerId -> { dpad, dir, btn }
  let bits = 0;
  function dirBits(x, y) {
    const r = dpad.getBoundingClientRect();
    const dx = x - (r.left + r.width / 2), dy = y - (r.top + r.height / 2);
    const dead = r.width * 0.12, k = 0.414; // setores de 45°: dá para apertar diagonal
    let b = 0;
    if (dy < -dead && -dy > k * Math.abs(dx)) b |= bit('up');
    if (dy > dead && dy > k * Math.abs(dx)) b |= bit('down');
    if (dx < -dead && -dx > k * Math.abs(dy)) b |= bit('left');
    if (dx > dead && dx > k * Math.abs(dy)) b |= bit('right');
    return b;
  }
  function inDpad(x, y) {
    const r = dpad.getBoundingClientRect();
    return Math.hypot(x - (r.left + r.width / 2), y - (r.top + r.height / 2)) < r.width * 0.8;
  }
  function btnAt(x, y) {
    const el = document.elementFromPoint(x, y);
    const b = el && el.closest('#touch [data-b]');
    return b ? b.dataset.b : null;
  }
  function update() {
    let nb = 0;
    ptrs.forEach(p => { nb |= p.dpad ? p.dir : (p.btn ? bit(p.btn) : 0); });
    if (nb & ~bits & ~15) { try { N.vibrate(12); } catch (e) { /* sem vibração */ } }
    bits = nb;
    Input.feed('Tch', 0, bits);
    dpad.querySelectorAll('i').forEach(a => a.classList.toggle('on', !!(bits & bit(a.className.split(' ')[0]))));
    box.querySelectorAll('[data-b]').forEach(el => el.classList.toggle('on', !!(bits & bit(el.dataset.b))));
  }
  addEventListener('pointerdown', e => {
    const x = e.clientX, y = e.clientY;
    if (inDpad(x, y)) ptrs.set(e.pointerId, { dpad: true, dir: dirBits(x, y) });
    else { const b = btnAt(x, y); if (!b) return; ptrs.set(e.pointerId, { dpad: false, btn: b }); }
    e.preventDefault();
    update();
  }, { passive: false });
  addEventListener('pointermove', e => {
    const p = ptrs.get(e.pointerId); if (!p) return;
    if (p.dpad) p.dir = dirBits(e.clientX, e.clientY); else p.btn = btnAt(e.clientX, e.clientY); // dá para escorregar o dedo
    update();
  });
  const up = e => { if (ptrs.delete(e.pointerId)) update(); };
  addEventListener('pointerup', up);
  addEventListener('pointercancel', up);
  addEventListener('touchmove', e => e.preventDefault(), { passive: false });
  addEventListener('contextmenu', e => e.preventDefault());
  addEventListener('blur', () => { ptrs.clear(); update(); });
})();
