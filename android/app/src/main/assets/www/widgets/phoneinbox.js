import { bridge, h, haptic, ago } from '../main.js';

// ---------------------------------------------------------------- the phone's own call and unread messages
// Fork: rows on top of the Notifications widget (the agent only serves widget types it knows, so this lives inside one).
// From the notifications the phone shows right now (PhoneInbox.kt): a call in progress, then per app the unread messages.
// Tap a row to open the chat. Read every 3 s while the widget is on screen; nothing leaves the phone.
let cache = { at: 0, json: '' };

export function phoneInboxJson() {
  if (!bridge || !bridge.phoneInbox) return '';
  if (Date.now() - cache.at > 3000) cache = { at: Date.now(), json: bridge.phoneInbox() || '' };
  return cache.json;
}

const mmss = (ms) => { const s = Math.max(0, Math.floor(ms / 1000)); return `${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')}`; };

export function phoneInboxRows(json) {
  let d;
  try { d = JSON.parse(json); } catch (_) { return []; }
  if (!d) return [];
  if (!d.access) {
    const e = h('div', 'ib-i', h('div', 'ib-h', h('b', null, '📱 Handy-Benachrichtigungen'), h('span', null, 'Zugriff erlauben')));
    e.style.setProperty('--lc', 'var(--dim)');
    e.addEventListener('click', () => { haptic(); bridge.openBridge(); });
    return [e];
  }
  const rows = [];
  if (d.call) {
    const c = d.call;
    const state = c.incoming ? 'klingelt' : c.since ? mmss(Date.now() - c.since) : (c.text || 'Anruf');
    const e = h('div', 'ib-i', h('div', 'ib-h', h('b', null, `📞 ${c.name || 'Anruf'}`), h('span', null, state)));
    e.style.setProperty('--lc', c.incoming ? '#f0b429' : '#3ecf6e');
    e.addEventListener('click', () => { haptic(); bridge.phoneInboxOpen(c.pkg); });
    rows.push(e);
  }
  for (const a of d.apps || []) {
    const img = a.icon ? h('img', 'pi-icon') : null;
    if (img) img.src = 'data:image/png;base64,' + a.icon;
    const head = h('div', 'ib-h', h('b', null, img, `${a.label} · ${a.count}`), h('span', null, ago(a.at)));
    const who = (a.who || []).join(', ');
    const e = h('div', 'ib-i', head, h('div', 'ib-t', who && a.text ? `${who}: ${a.text}` : who || a.text));
    e.style.setProperty('--lc', '#d97757');
    e.addEventListener('click', () => { haptic(); bridge.phoneInboxOpen(a.pkg); });
    rows.push(e);
  }
  return rows;
}
