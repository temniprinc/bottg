// Telegram-бот расписания Top Academy для бесплатного Cloudflare Workers (webhook + Cron Trigger + D1).
const API = 'https://msapi.top-academy.ru';
const JH = { 'Origin': 'https://journal.top-academy.ru', 'Referer': 'https://journal.top-academy.ru/', 'User-Agent': 'Mozilla/5.0' };
const WD = ['Вс', 'Пн', 'Вт', 'Ср', 'Чт', 'Пт', 'Сб'];
const CACHE_TTL_MS = 10 * 60 * 1000;
const MORNING_FROM = 7 * 3600 + 30 * 60;
const MORNING_UNTIL = 10 * 3600;
const MAIN_KB = { keyboard: [[{ text: 'Сегодня' }, { text: 'Завтра' }], [{ text: 'На неделю' }, { text: '⚙️ Настройки' }]], resize_keyboard: true };
const COMMANDS = [['start', 'Начать / открыть меню'], ['login', 'Войти в журнал'], ['logout', 'Выйти и удалить мои данные'], ['today', 'Расписание на сегодня'], ['tomorrow', 'Расписание на завтра'], ['week', 'Расписание на неделю'], ['date', 'Расписание на дату: /date 2026-10-30'], ['settings', 'Настройки уведомлений'], ['remind', 'Напоминания: /remind 15, /remind off'], ['me', 'Под каким аккаунтом я вошёл'], ['help', 'Список команд']];

// ---------- Дата и время ----------
function localNow(env) {
  const parts = new Intl.DateTimeFormat('en-CA', { timeZone: env.REMINDER_TZ || 'Europe/Moscow', year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: false }).formatToParts(new Date());
  const p = {};
  for (const x of parts) p[x.type] = x.value;
  const h = p.hour === '24' ? 0 : Number(p.hour);
  return { date: p.year + '-' + p.month + '-' + p.day, sec: h * 3600 + Number(p.minute) * 60 + Number(p.second) };
}
function addDays(iso, n) { const d = new Date(iso + 'T00:00:00Z'); d.setUTCDate(d.getUTCDate() + n); return d.toISOString().slice(0, 10); }
function weekday(iso) { return new Date(iso + 'T00:00:00Z').getUTCDay(); }
function fmtDate(iso) { return iso.slice(8, 10) + '.' + iso.slice(5, 7) + '.' + iso.slice(0, 4); }
function title(iso) { return '📅 ' + WD[weekday(iso)] + ', ' + fmtDate(iso); }

// ---------- Telegram ----------
async function tg(env, method, payload) {
  const r = await fetch('https://api.telegram.org/bot' + env.BOT_TOKEN + '/' + method, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(payload) });
  const j = await r.json();
  if (!j.ok) { const e = new Error('Telegram: ' + j.description); e.code = j.error_code; throw e; }
  return j.result;
}
function send(env, id, text, markup) { return tg(env, 'sendMessage', markup ? { chat_id: id, text, reply_markup: markup } : { chat_id: id, text }); }

// ---------- Шифрование паролей (AES-GCM, ключ ENCRYPTION_KEY = Base64 от 32 байт) ----------
function b64(a) { let s = ''; for (const c of a) s += String.fromCharCode(c); return btoa(s); }
function unb64(s) { const bin = atob(s); const a = new Uint8Array(bin.length); for (let i = 0; i < bin.length; i++) a[i] = bin.charCodeAt(i); return a; }
async function aesKey(env) { return crypto.subtle.importKey('raw', unb64(env.ENCRYPTION_KEY), 'AES-GCM', false, ['encrypt', 'decrypt']); }
async function encrypt(env, text) {
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const ct = new Uint8Array(await crypto.subtle.encrypt({ name: 'AES-GCM', iv }, await aesKey(env), new TextEncoder().encode(text)));
  const all = new Uint8Array(12 + ct.length); all.set(iv); all.set(ct, 12);
  return b64(all);
}
async function decrypt(env, s) {
  const all = unb64(s);
  const pt = await crypto.subtle.decrypt({ name: 'AES-GCM', iv: all.slice(0, 12) }, await aesKey(env), all.slice(12));
  return new TextDecoder().decode(pt);
}

// ---------- База (D1) ----------
async function getUser(env, id) { return env.DB.prepare('SELECT * FROM users WHERE tg_id=?').bind(id).first(); }
async function setState(env, id, step, username, passwordEnc) {
  await env.DB.prepare('INSERT INTO login_state (tg_id, step, username, password_enc) VALUES (?,?,?,?) ON CONFLICT(tg_id) DO UPDATE SET step=excluded.step, username=excluded.username, password_enc=excluded.password_enc').bind(id, step, username, passwordEnc).run();
}
async function clearState(env, id) { await env.DB.prepare('DELETE FROM login_state WHERE tg_id=?').bind(id).run(); }
async function setNotify(env, id, on) {
  const st = [env.DB.prepare('UPDATE users SET remind_on=? WHERE tg_id=?').bind(on ? 1 : 0, id)];
  if (on) st.push(env.DB.prepare('DELETE FROM schedule_snapshots WHERE tg_id=?').bind(id));
  await env.DB.batch(st);
}
async function wasSent(env, id, d, k) { return !!(await env.DB.prepare('SELECT 1 FROM sent_reminders WHERE tg_id=? AND d=? AND key=?').bind(id, d, k).first()); }
async function markSent(env, id, d, k) { await env.DB.prepare('INSERT OR IGNORE INTO sent_reminders (tg_id, d, key) VALUES (?,?,?)').bind(id, d, k).run(); }

// ---------- API журнала ----------
async function journalLogin(env, username, password, idCity) {
  const r = await fetch(API + '/api/v2/auth/login', { method: 'POST', headers: { ...JH, 'Content-Type': 'application/json' }, body: JSON.stringify({ application_key: env.TOP_APPLICATION_KEY, id_city: idCity, username, password }) });
  if (!r.ok) { const e = new Error('Журнал: HTTP ' + r.status); e.status = r.status; throw e; }
  const j = await r.json();
  if (!j.access_token) { const e = new Error('Журнал не вернул токен'); e.status = 401; throw e; }
  return j.access_token;
}
async function getDay(env, user, iso) {
  let token = user.token;
  for (let i = 0; i < 2; i++) {
    if (!token) {
      token = await journalLogin(env, user.username, await decrypt(env, user.password_enc), user.id_city);
      await env.DB.prepare('UPDATE users SET token=? WHERE tg_id=?').bind(token, user.tg_id).run();
      user.token = token;
    }
    const r = await fetch(API + '/api/v2/schedule/operations/get-by-date?date_filter=' + iso, { headers: { ...JH, Authorization: 'Bearer ' + token } });
    if (r.status === 401) { token = null; continue; }
    if (!r.ok) throw new Error('Журнал: HTTP ' + r.status);
    const data = await r.json();
    return (Array.isArray(data) ? data : []).sort((a, b) => String(a.started_at || '').localeCompare(String(b.started_at || '')));
  }
  throw new Error('Не удалось авторизоваться — возможно, сменился пароль. Сделай /login заново.');
}

// ---------- Форматирование ----------
const has = v => v !== undefined && v !== null && typeof v !== 'object' && String(v).trim() !== '';
const hhmm = s => String(s || '').slice(0, 5);
function pick(l, ...keys) {
  for (const k of keys) if (has(l[k])) return String(l[k]);
  const t = l.teacher;
  if (t && typeof t === 'object') for (const k of keys) if (has(t[k])) return String(t[k]);
  return '';
}
function teacher(l) { if (typeof l.teacher === 'string' && l.teacher.trim()) return l.teacher; return pick(l, 'teacher_name', 'teacher_full_name', 'full_name', 'fio') || '—'; }
const CONTACT_KEYS = [['teacher_email', 'email'], ['teacher_phone', 'телефон'], ['teacher_contacts', 'контакты'], ['email', 'email'], ['phone', 'телефон'], ['contacts', 'контакты']];
function contacts(l) {
  const out = []; const srcs = [l];
  if (l.teacher && typeof l.teacher === 'object') srcs.push(l.teacher);
  for (const s of srcs) for (const [k, label] of CONTACT_KEYS) if (has(s[k])) { const it = label + ': ' + s[k]; if (!out.includes(it)) out.push(it); }
  return out;
}
function lessonUrl(l) { const m = JSON.stringify(l).match(/https?:\/\/[^\s"<>\\]+/); return m ? m[0].replace(/[).,]+$/, '') : null; }
function lessonLine(l) { return (l.lesson ?? '?') + '. ' + hhmm(l.started_at) + '–' + hhmm(l.finished_at) + '  ' + (l.subject_name || '—') + '\n    👤 ' + teacher(l) + '  🚪 ' + (l.room_name || '—'); }
function dayText(iso, lessons, emptyText) {
  if (!lessons.length) return title(iso) + '\n' + emptyText;
  let s = title(iso);
  for (const l of lessons) {
    s += '\n\n' + lessonLine(l);
    const u = lessonUrl(l); if (u) s += '\n    🔗 Онлайн-занятие: ' + u;
    const c = contacts(l); if (c.length) s += '\n    ✉️ ' + c.join('; ');
  }
  return s + '\n\nПодробности пары — кнопкой под сообщением 👇';
}
function lessonsKb(iso, lessons) {
  if (!lessons.length) return undefined;
  return { inline_keyboard: lessons.map((l, i) => [{ text: ((l.lesson ?? '?') + '. ' + hhmm(l.started_at) + ' ' + (l.subject_name || 'Пара')).slice(0, 60), callback_data: 'les:' + iso + ':' + i }]) };
}
function details(iso, l) {
  const out = [title(iso), (l.lesson ?? '?') + '. ' + hhmm(l.started_at) + '–' + hhmm(l.finished_at) + '  ' + (l.subject_name || '—')];
  const add = (k, v) => { if (has(v)) out.push(k + ': ' + v); };
  add('Тип занятия', pick(l, 'lesson_type', 'type_name', 'type', 'kind', 'form', 'format'));
  add('Преподаватель', teacher(l));
  const c = contacts(l); if (c.length) out.push('Контакты преподавателя: ' + c.join('; '));
  add('Аудитория', l.room_name);
  add('Корпус', pick(l, 'building_name', 'building', 'corpus_name', 'corpus', 'campus', 'address'));
  add('Группа', pick(l, 'group_name', 'group'));
  const u = lessonUrl(l); if (u) out.push('🔗 Подключиться онлайн: ' + u);
  add('Тема', pick(l, 'theme', 'topic'));
  add('Комментарий', pick(l, 'comment', 'comments', 'description', 'note', 'notes'));
  add('Домашнее задание', pick(l, 'homework', 'home_task'));
  return out.join('\n');
}
function emptyFor(d, today) { return d === today ? 'На сегодня занятий нет' : d === addDays(today, 1) ? 'На завтра занятий нет' : 'Занятий нет'; }
async function sendDays(env, user, dates, today) {
  for (const d of dates) { const ls = await getDay(env, user, d); await send(env, user.tg_id, dayText(d, ls, emptyFor(d, today)), lessonsKb(d, ls)); }
}
function settingsText(u) {
  const on = u.remind_on !== 0;
  return '⚙️ Настройки\n\nУведомления ' + (on ? 'включены 🔔' : 'выключены 🔕') + '\n\nКогда уведомления включены, бот присылает:\n• расписание на день в 07:30\n• напоминание за ' + (u.remind_min || 15) + ' мин до пары\n• сообщение, если пару отменили, перенесли или изменили';
}
function settingsKb(u) { const on = u.remind_on !== 0; return { inline_keyboard: [[{ text: on ? '🔕 Выключить уведомления' : '🔔 Включить уведомления', callback_data: on ? 'notify:off' : 'notify:on' }]] }; }

// ---------- Сообщения ----------
async function remind(env, user, text) {
  const id = user.tg_id; const arg = (text.split(/\s+/)[1] || '').toLowerCase();
  if (['off', 'выкл', '0'].includes(arg)) { await setNotify(env, id, false); return send(env, id, 'Напоминания выключены 🔕 Включить: /remind on'); }
  if (['on', 'вкл'].includes(arg)) await setNotify(env, id, true);
  else if (arg) {
    const n = Number(arg);
    if (!/^\d+$/.test(arg) || n < 1 || n > 120) return send(env, id, 'Укажи число минут от 1 до 120, например: /remind 15');
    await setNotify(env, id, true);
    await env.DB.prepare('UPDATE users SET remind_min=? WHERE tg_id=?').bind(n, id).run();
  }
  const u = await getUser(env, id);
  return send(env, id, settingsText(u), settingsKb(u));
}

async function onMessage(env, m) {
  const id = m.from.id; const text = (m.text || '').trim(); const today = localNow(env).date;
  if (text === '/start' || text === '/login') {
    if (text === '/start' && await getUser(env, id)) return send(env, id, 'Ты уже вошёл. Выбери расписание 👇', MAIN_KB);
    await setState(env, id, 'username', null, null);
    return send(env, id, 'Войдём в твой журнал. Бот сохранит логин и пароль в зашифрованном виде, только чтобы получать твоё расписание. Удалить данные: /logout.\n\nВведи логин:', { remove_keyboard: true });
  }
  if (text === '/logout') {
    await env.DB.batch(['users', 'sent_reminders', 'schedule_snapshots', 'schedule_cache', 'login_state'].map(t => env.DB.prepare('DELETE FROM ' + t + ' WHERE tg_id=?').bind(id)));
    return send(env, id, 'Твои данные удалены. Войти снова: /login', { remove_keyboard: true });
  }
  if (text === '/help') return send(env, id, 'Доступные команды:\n\n' + COMMANDS.map(([c, d]) => '/' + c + ' — ' + d).join('\n'));

  const st = await env.DB.prepare('SELECT * FROM login_state WHERE tg_id=?').bind(id).first();
  if (st) {
    if (st.step === 'username') {
      if (!text || text.startsWith('/')) return send(env, id, 'Введи логин от журнала обычным текстом:');
      await setState(env, id, 'password', text, null);
      return send(env, id, 'Теперь пароль (сообщение я сразу удалю):');
    }
    if (st.step === 'password') {
      try { await tg(env, 'deleteMessage', { chat_id: id, message_id: m.message_id }); } catch { }
      await setState(env, id, 'city', st.username, await encrypt(env, m.text || ''));
      return send(env, id, 'Отправь ID своего города (цифрой), либо «-», если не знаешь.');
    }
    if (st.step === 'city') {
      const idCity = /^\d+$/.test(text) ? Number(text) : null;
      let token;
      try { token = await journalLogin(env, st.username, await decrypt(env, st.password_enc), idCity); }
      catch (e) {
        if (!e.status || e.status >= 500) { await clearState(env, id); return send(env, id, 'Журнал сейчас не отвечает. Попробуй войти позже: /login'); }
        await setState(env, id, 'username', null, null);
        return send(env, id, 'Не получилось войти: неверный логин, пароль или город. Давай ещё раз, введи логин:');
      }
      await env.DB.prepare('INSERT INTO users (tg_id, tg_username, username, password_enc, id_city, token, remind_on, remind_min) VALUES (?,?,?,?,?,?,1,15) ON CONFLICT(tg_id) DO UPDATE SET tg_username=excluded.tg_username, username=excluded.username, password_enc=excluded.password_enc, id_city=excluded.id_city, token=excluded.token').bind(id, m.from.username || null, st.username, st.password_enc, idCity, token).run();
      await clearState(env, id);
      return send(env, id, 'Готово, ты вошёл ✅\nУведомления включены: расписание в 07:30, напоминание за 15 мин до пары и сообщения об изменениях. Выключить: ⚙️ Настройки', MAIN_KB);
    }
  }

  const user = await getUser(env, id);
  if (!user) return send(env, id, 'Сначала войди: /login');
  try {
    if (text === 'Сегодня' || text === '/today') return await sendDays(env, user, [today], today);
    if (text === 'Завтра' || text === '/tomorrow') return await sendDays(env, user, [addDays(today, 1)], today);
    if (text === 'На неделю' || text === 'Неделя' || text === '/week') {
      const mon = addDays(today, -((weekday(today) + 6) % 7));
      return await sendDays(env, user, [0, 1, 2, 3, 4, 5, 6].map(i => addDays(mon, i)), today);
    }
    if (text.startsWith('/date')) {
      const d = text.split(/\s+/)[1] || '';
      if (!/^\d{4}-\d{2}-\d{2}$/.test(d)) return send(env, id, 'Формат: /date 2026-10-30');
      return await sendDays(env, user, [d], today);
    }
  } catch (e) { return send(env, id, 'Ошибка: ' + e.message); }
  if (text === '⚙️ Настройки' || text === '/settings') return send(env, id, settingsText(user), settingsKb(user));
  if (text.startsWith('/remind')) return remind(env, user, text);
  if (text === '/me') return send(env, id, 'Ты вошёл как: ' + user.username + '\nГород (ID): ' + (user.id_city ?? 'не указан'));
  return send(env, id, 'Выбери расписание кнопкой ниже 👇', MAIN_KB);
}

async function onCallback(env, c) {
  const id = c.from.id; const data = c.data || ''; const user = await getUser(env, id);
  if (!user) return tg(env, 'answerCallbackQuery', { callback_query_id: c.id, text: 'Сначала войди: /login', show_alert: true });
  if (data === 'notify:on' || data === 'notify:off') {
    const on = data === 'notify:on';
    await setNotify(env, id, on);
    const u = await getUser(env, id);
    try { await tg(env, 'editMessageText', { chat_id: id, message_id: c.message.message_id, text: settingsText(u), reply_markup: settingsKb(u) }); } catch { }
    return tg(env, 'answerCallbackQuery', { callback_query_id: c.id, text: on ? 'Уведомления включены 🔔' : 'Уведомления выключены 🔕' });
  }
  if (data.startsWith('les:')) {
    const [, d, i] = data.split(':');
    try {
      const l = (await getDay(env, user, d))[Number(i)];
      if (!l) throw new Error('пара не найдена');
      await send(env, id, details(d, l));
      return tg(env, 'answerCallbackQuery', { callback_query_id: c.id });
    } catch (e) { return tg(env, 'answerCallbackQuery', { callback_query_id: c.id, text: 'Не удалось открыть пару: ' + e.message, show_alert: true }); }
  }
  return tg(env, 'answerCallbackQuery', { callback_query_id: c.id });
}

// ---------- Уведомления (Cron Trigger раз в минуту) ----------
const FIELDS = [['start', 'начало'], ['end', 'конец'], ['subject', 'предмет'], ['room', 'аудитория'], ['teacher', 'преподаватель']];
function snapshotOf(ls) {
  return ls.map(l => { const start = hhmm(l.started_at); return { id: String(l.lesson || start || l.subject_name || ''), start, end: hhmm(l.finished_at), subject: String(l.subject_name || '—'), room: String(l.room_name || '—'), teacher: teacher(l) }; });
}
const short = v => v.start + '–' + v.end + ' «' + v.subject + '», ауд. ' + v.room;
function describeChanges(oldL, newL) {
  const om = new Map(oldL.map(v => [v.id, v])); const nm = new Map(newL.map(v => [v.id, v])); const out = [];
  for (const [k, o] of om) {
    const n = nm.get(k);
    if (n) { const ds = FIELDS.filter(([f]) => o[f] !== n[f]).map(([f, lab]) => lab + ': ' + o[f] + ' → ' + n[f]); if (ds.length) out.push('🔄 Пара ' + k + ' (' + n.subject + ') изменилась:\n    ' + ds.join('\n    ')); }
  }
  let removed = [...om.keys()].filter(k => !nm.has(k)); let added = [...nm.keys()].filter(k => !om.has(k));
  for (const rk of [...removed]) {
    const ak = added.find(k => nm.get(k).subject === om.get(rk).subject);
    if (ak !== undefined) { out.push('🔁 Пара перенесена: было ' + short(om.get(rk)) + ' → стало ' + short(nm.get(ak))); removed = removed.filter(x => x !== rk); added = added.filter(x => x !== ak); }
  }
  for (const k of removed) out.push('❌ Пара отменена: ' + short(om.get(k)));
  for (const k of added) out.push('➕ Добавлена пара: ' + short(nm.get(k)));
  return out;
}
async function cachedDay(env, user, d, ctx) {
  const row = await env.DB.prepare('SELECT data, fetched_at FROM schedule_cache WHERE tg_id=? AND d=?').bind(user.tg_id, d).first();
  if (row && Date.now() - row.fetched_at < CACHE_TTL_MS) return JSON.parse(row.data);
  if (ctx.budget <= 0) return row ? JSON.parse(row.data) : null;
  ctx.budget -= 2;
  const ls = await getDay(env, user, d);
  await env.DB.prepare('INSERT INTO schedule_cache (tg_id, d, data, fetched_at) VALUES (?,?,?,?) ON CONFLICT(tg_id, d) DO UPDATE SET data=excluded.data, fetched_at=excluded.fetched_at').bind(user.tg_id, d, JSON.stringify(ls), Date.now()).run();
  return ls;
}
async function notifyUser(env, user, now, ctx) {
  const id = user.tg_id; const today = now.date; const tomorrow = addDays(today, 1); const mins = user.remind_min || 15;
  const lessons = await cachedDay(env, user, today, ctx);
  if (!lessons) return;
  const tm = await cachedDay(env, user, tomorrow, ctx);
  for (const [d, ls] of [[today, lessons], [tomorrow, tm]]) {
    if (!ls) continue;
    const snap = snapshotOf(ls); const nd = JSON.stringify(snap);
    const row = await env.DB.prepare('SELECT data FROM schedule_snapshots WHERE tg_id=? AND d=?').bind(id, d).first();
    if (row && row.data === nd) continue;
    if (row) {
      const ch = describeChanges(JSON.parse(row.data), snap);
      if (ch.length) { ctx.budget--; await send(env, id, '⚠️ Изменения в расписании на ' + WD[weekday(d)] + ', ' + fmtDate(d) + ':\n\n' + ch.join('\n\n')); }
    }
    await env.DB.prepare('INSERT INTO schedule_snapshots (tg_id, d, data) VALUES (?,?,?) ON CONFLICT(tg_id, d) DO UPDATE SET data=excluded.data').bind(id, d, nd).run();
  }
  if (now.sec >= MORNING_FROM && now.sec < MORNING_UNTIL && !(await wasSent(env, id, today, 'morning'))) {
    ctx.budget--;
    await send(env, id, '☀️ Доброе утро! Расписание на сегодня:\n\n' + dayText(today, lessons, 'На сегодня занятий нет'), lessonsKb(today, lessons));
    await markSent(env, id, today, 'morning');
  }
  for (const l of lessons) {
    const m = /(\d{1,2}):(\d{2})/.exec(String(l.started_at || ''));
    if (!m) continue;
    const left = Number(m[1]) * 3600 + Number(m[2]) * 60 - now.sec;
    if (left <= 0 || left > mins * 60) continue;
    const key = (l.lesson ?? '') + '|' + (l.started_at ?? '') + '|' + (l.subject_name ?? '');
    if (await wasSent(env, id, today, key)) continue;
    ctx.budget--;
    const u = lessonUrl(l);
    await send(env, id, '⏰ Через ' + Math.max(1, Math.ceil(left / 60)) + ' мин начнётся пара!\n\n' + lessonLine(l) + (u ? '\n    🔗 ' + u : ''));
    await markSent(env, id, today, key);
  }
}
async function runCron(env) {
  const now = localNow(env); const ctx = { budget: 40 };
  await env.DB.batch(['sent_reminders', 'schedule_snapshots', 'schedule_cache'].map(t => env.DB.prepare('DELETE FROM ' + t + ' WHERE d < ?').bind(now.date)));
  const { results } = await env.DB.prepare('SELECT * FROM users WHERE COALESCE(remind_on, 1)=1').all();
  for (const user of results) {
    if (ctx.budget <= 0) break;
    try { await notifyUser(env, user, now, ctx); }
    catch (e) {
      if (e.code === 403) await env.DB.prepare('UPDATE users SET remind_on=0 WHERE tg_id=?').bind(user.tg_id).run();
      else console.log('notify ' + user.tg_id + ': ' + e.message);
    }
  }
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (url.pathname === '/telegram' && request.method === 'POST') {
      if (env.BOT_WEBHOOK_SECRET && request.headers.get('X-Telegram-Bot-Api-Secret-Token') !== env.BOT_WEBHOOK_SECRET) return new Response('forbidden', { status: 403 });
      try { const u = await request.json(); if (u.message) await onMessage(env, u.message); else if (u.callback_query) await onCallback(env, u.callback_query); }
      catch (e) { console.log('update error: ' + (e.stack || e)); }
      return new Response('ok');
    }
    if (url.pathname === '/setup') {
      if (!env.BOT_WEBHOOK_SECRET || url.searchParams.get('key') !== env.BOT_WEBHOOK_SECRET) return new Response('forbidden', { status: 403 });
      await tg(env, 'setWebhook', { url: url.origin + '/telegram', secret_token: env.BOT_WEBHOOK_SECRET, allowed_updates: ['message', 'callback_query'] });
      await tg(env, 'setMyCommands', { commands: COMMANDS.map(([command, description]) => ({ command, description })) });
      return new Response('Webhook установлен ✅', { headers: { 'Content-Type': 'text/plain; charset=utf-8' } });
    }
    return new Response('Schedule bot is running');
  },
  async scheduled(event, env, ctx) { ctx.waitUntil(runCron(env)); }
};
