import { bridge, h, haptic } from '../main.js';

// ---------------------------------------------------------------- Hey Claude key
// An extra key in the Shortcuts widget (the agent only serves widget types it knows, so this lives inside one).
// A tap does what saying "Hey Claude" does (WakeWord.fire): with a laptop address set on the Phone bridge screen the
// request goes to the laptop (LaptopVoice), otherwise the phone's assistant opens. Works with the wake word switch off.
export function heyClaudeKey() {
  if (!bridge || !bridge.heyClaude) return null;
  const b = h('button', 'key', h('span', 'k-icon', '✳'), h('span', 'k-label', 'Hey Claude'));
  b.style.setProperty('--k', '#d97757');
  b.addEventListener('click', () => { haptic(); bridge.heyClaude(); });
  return b;
}
