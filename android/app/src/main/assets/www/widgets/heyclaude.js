import { bridge, h, haptic, icon } from '../main.js';
import { W } from '../registry.js';

// ---------------------------------------------------------------- Hey Claude button
// A tap does what saying "Hey Claude" does (WakeWord.fire): with a laptop address set on the Phone bridge screen the
// request goes to the laptop (LaptopVoice), otherwise the phone's assistant opens. Works with the wake word switch off.
W.heyclaude = {
  needs: [],
  create(box) {
    box.classList.add('hc');
    const b = h('button', 'hc-btn', icon('mic'));
    b.append(h('span', 'hc-label', 'Hey Claude'));
    b.setAttribute('aria-label', 'Hey Claude');
    b.style.cssText = 'width:100%;height:100%;display:flex;flex-direction:column;align-items:center;justify-content:center;gap:.4em;' +
      'border:0;border-radius:inherit;background:transparent;color:inherit;font:inherit;font-size:1.2em';
    b.disabled = !(bridge && bridge.heyClaude);
    b.addEventListener('click', () => { haptic(); bridge.heyClaude(); });
    box.append(b);
    return { update() {}, destroy() {} };
  },
};
