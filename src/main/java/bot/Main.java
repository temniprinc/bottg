package bot;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
public class Main {
  static final ObjectMapper J = new ObjectMapper();
  static final HttpClient HTTP = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build();
  static final String NL = String.valueOf((char) 10);
  static final String BOT = req("BOT_TOKEN");
  static final String APP = req("TOP_APPLICATION_KEY");
  static final String SECRET = System.getenv().getOrDefault("BOT_WEBHOOK_SECRET", "");
  static final ZoneId TZ = ZoneId.of(System.getenv().getOrDefault("REMINDER_TZ", "Europe/Moscow"));
  static final String API = "https://msapi.top-academy.ru";
  static final String TG = "https://api.telegram.org/bot" + BOT;
  static final Path DB = Path.of(System.getenv().getOrDefault("DATA_DIR", "/data"), "users.db");
  static final Map<Long, String> STATES = new ConcurrentHashMap<>();
  static final Map<Long, Map<String, String>> FORM = new ConcurrentHashMap<>();
  static final Map<String, Long> CACHE_AT = new ConcurrentHashMap<>();
  static final Map<String, JsonNode> CACHE = new ConcurrentHashMap<>();
  static final DateTimeFormatter DAYF = DateTimeFormatter.ofPattern("dd.MM.yyyy");
  static final String[] WD = {"Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс"};
  static Connection db;
  static String req(String k) { String v = System.getenv(k); if (v == null || v.isBlank()) throw new IllegalStateException("Missing env: " + k); return v; }
  public static void main(String[] args) throws Exception {
    Files.createDirectories(DB.getParent());
    db = DriverManager.getConnection("jdbc:sqlite:" + DB);
    try (Statement s = db.createStatement()) {
      s.execute("CREATE TABLE IF NOT EXISTS users(tg_id INTEGER PRIMARY KEY, tg_username TEXT, username TEXT NOT NULL, password_enc TEXT NOT NULL, id_city INTEGER, token TEXT, created_at TEXT DEFAULT CURRENT_TIMESTAMP, remind_on INTEGER DEFAULT 1, remind_min INTEGER DEFAULT 15)");
      s.execute("CREATE TABLE IF NOT EXISTS sent_reminders(tg_id INTEGER, d TEXT, key TEXT, PRIMARY KEY(tg_id, d, key))");
      s.execute("CREATE TABLE IF NOT EXISTS schedule_snapshots(tg_id INTEGER, d TEXT, data TEXT, PRIMARY KEY(tg_id, d))");
      s.execute("UPDATE users SET remind_min=15 WHERE remind_min IS NULL OR remind_min=10");
    }
    HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", 8080), 0);
    server.createContext("/telegram", Main::webhook);
    server.createContext("/__scheduled", x -> { try { notifyAllUsers(); reply(x, 200, "ok"); } catch (Exception e) { e.printStackTrace(); reply(x, 500, "error"); } });
    server.createContext("/health", x -> reply(x, 200, "ok"));
    server.setExecutor(Executors.newCachedThreadPool());
    server.start();
    System.out.println("Java schedule bot listening on 8080");
  }
  static void webhook(HttpExchange x) throws java.io.IOException {
    if (!SECRET.isBlank() && !SECRET.equals(x.getRequestHeaders().getFirst("X-Telegram-Bot-Api-Secret-Token"))) { reply(x, 403, "forbidden"); return; }
    try { JsonNode u = J.readTree(x.getRequestBody()); if (u.has("message")) onMessage(u.get("message")); else if (u.has("callback_query")) onCallback(u.get("callback_query")); reply(x, 200, "ok"); }
    catch (Exception e) { e.printStackTrace(); reply(x, 500, "error"); }
  }
  static void reply(HttpExchange x, int code, String body) throws java.io.IOException { byte[] b = body.getBytes(StandardCharsets.UTF_8); x.sendResponseHeaders(code, b.length); try (var o = x.getResponseBody()) { o.write(b); } }
  static ObjectNode obj() { return J.createObjectNode(); }
  static JsonNode tg(String method, ObjectNode p) throws Exception { HttpRequest r = HttpRequest.newBuilder(URI.create(TG + "/" + method)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(J.writeValueAsString(p))).build(); JsonNode n = J.readTree(HTTP.send(r, HttpResponse.BodyHandlers.ofString()).body()); if (!n.path("ok").asBoolean()) throw new RuntimeException(n.toString()); return n.path("result"); }
  static void send(long id, String text, JsonNode markup) throws Exception { ObjectNode p = obj().put("chat_id", id).put("text", text); if (markup != null) p.set("reply_markup", markup); tg("sendMessage", p); }
  static void send(long id, String text) throws Exception { send(id, text, null); }
  static ObjectNode kb(String[][] rows) { ObjectNode k = obj().put("resize_keyboard", true); ArrayNode a = J.createArrayNode(); for (String[] row : rows) { ArrayNode r = J.createArrayNode(); for (String t : row) r.add(obj().put("text", t)); a.add(r); } k.set("keyboard", a); return k; }
  static ObjectNode mainKb() { return kb(new String[][]{{"Сегодня", "Завтра"}, {"На неделю", "⚙️ Настройки"}}); }
  static void onMessage(JsonNode m) throws Exception {
    long id = m.path("from").path("id").asLong();
    String text = m.path("text").asText("");
    if (text.equals("/start") || text.equals("/login")) {
      if (text.equals("/start") && user(id) != null) { send(id, "Ты уже вошёл. Выбери расписание 👇", mainKb()); return; }
      STATES.put(id, "username"); FORM.put(id, new HashMap<>());
      send(id, "Войдём в твой журнал. Пароль хранится зашифрованным, удалить данные: /logout." + NL + NL + "Введи логин:"); return;
    }
    if (text.equals("/logout")) { exec("DELETE FROM users WHERE tg_id=?", id); exec("DELETE FROM sent_reminders WHERE tg_id=?", id); exec("DELETE FROM schedule_snapshots WHERE tg_id=?", id); STATES.remove(id); FORM.remove(id); send(id, "Твои данные удалены. Войти снова: /login"); return; }
    String st = STATES.get(id);
    if (st != null) {
      Map<String, String> f = FORM.computeIfAbsent(id, k -> new HashMap<>());
      if (st.equals("username")) { if (text.isBlank() || text.startsWith("/")) { send(id, "Введи логин от журнала обычным текстом:"); return; } f.put("username", text.trim()); STATES.put(id, "password"); send(id, "Теперь пароль (сообщение я сразу удалю):"); return; }
      if (st.equals("password")) { f.put("password", text); try { tg("deleteMessage", obj().put("chat_id", id).put("message_id", m.path("message_id").asLong())); } catch (Exception ignored) { } STATES.put(id, "city"); send(id, "Отправь ID своего города цифрой или «-», если не знаешь:"); return; }
      if (st.equals("city")) { Integer city = isDigits(text.trim()) ? Integer.valueOf(text.trim()) : null; try { String token = login(f.get("username"), f.get("password"), city); saveUser(id, m.path("from").path("username").asText(null), f.get("username"), f.get("password"), city, token); STATES.remove(id); FORM.remove(id); send(id, "Готово, ты вошёл ✅" + NL + "Уведомления включены: расписание в 07:30, напоминание за 15 мин до пары и сообщения об изменениях.", mainKb()); } catch (Exception e) { STATES.put(id, "username"); f.clear(); send(id, "Не получилось войти: неверный логин, пароль или город. Давай ещё раз, введи логин:"); } return; }
    }
    if (text.equals("Сегодня") || text.equals("/today")) { sendDay(id, LocalDate.now(TZ)); return; }
    if (text.equals("Завтра") || text.equals("/tomorrow")) { sendDay(id, LocalDate.now(TZ).plusDays(1)); return; }
    if (text.equals("На неделю") || text.equals("Неделя") || text.equals("/week")) { LocalDate mon = LocalDate.now(TZ).with(DayOfWeek.MONDAY); for (int i = 0; i < 7; i++) sendDay(id, mon.plusDays(i)); return; }
    if (text.startsWith("/date")) { String[] p = text.split(" +"); if (p.length > 1) { try { sendDay(id, LocalDate.parse(p[1])); return; } catch (Exception ignored) { } } send(id, "Формат: /date 2026-10-30"); return; }
    if (text.equals("⚙️ Настройки") || text.equals("/settings")) { settings(id); return; }
    if (text.startsWith("/remind")) { remind(id, text); return; }
    if (text.equals("/me")) { JsonNode u = user(id); send(id, u == null ? "Ты не вошёл. Войти: /login" : "Ты вошёл как: " + u.path("username").asText() + NL + "Город (ID): " + (u.has("id_city") ? u.path("id_city").asText() : "не указан")); return; }
    if (text.equals("/help")) send(id, "/start — меню" + NL + "/login — войти в журнал" + NL + "/logout — выйти и удалить данные" + NL + "/today, /tomorrow, /week — расписание" + NL + "/settings — настройки уведомлений" + NL + "/remind 15, /remind off — напоминания");
  }
  static boolean isDigits(String s) { if (s.isEmpty()) return false; for (int i = 0; i < s.length(); i++) if (!Character.isDigit(s.charAt(i))) return false; return true; }
  static void onCallback(JsonNode c) throws Exception {
    String data = c.path("data").asText(); long id = c.path("from").path("id").asLong(); String cq = c.path("id").asText();
    if (data.startsWith("notify:")) { boolean on = data.endsWith("on"); exec("UPDATE users SET remind_on=? WHERE tg_id=?", on ? 1 : 0, id); if (on) exec("DELETE FROM schedule_snapshots WHERE tg_id=?", id); tg("answerCallbackQuery", obj().put("callback_query_id", cq).put("text", on ? "Уведомления включены 🔔" : "Уведомления выключены 🔕")); settings(id); return; }
    if (data.startsWith("les:")) { String[] p = data.split(":"); LocalDate d = LocalDate.parse(p[1]); JsonNode a = day(id, d); int i = Integer.parseInt(p[2]); if (i >= 0 && i < a.size()) send(id, details(d, a.get(i))); tg("answerCallbackQuery", obj().put("callback_query_id", cq)); }
  }
  static String login(String u, String p, Integer city) throws Exception { ObjectNode b = obj().put("application_key", APP).put("username", u).put("password", p); if (city == null) b.putNull("id_city"); else b.put("id_city", city); return api("POST", "/api/v2/auth/login", null, b).path("access_token").asText(); }
  static JsonNode api(String method, String path, String bearer, ObjectNode body) throws Exception { HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(API + path)).header("Origin", "https://journal.top-academy.ru").header("Referer", "https://journal.top-academy.ru/").header("User-Agent", "Mozilla/5.0"); if (bearer != null) b.header("Authorization", "Bearer " + bearer); if (method.equals("POST")) b.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(J.writeValueAsString(body))); else b.GET(); HttpResponse<String> r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString()); if (r.statusCode() < 200 || r.statusCode() >= 300) throw new RuntimeException("Journal HTTP " + r.statusCode()); return J.readTree(r.body()); }
  static JsonNode user(long id) throws Exception { try (PreparedStatement p = db.prepareStatement("SELECT tg_id, username, password_enc, id_city, token, remind_on, remind_min FROM users WHERE tg_id=?")) { p.setLong(1, id); try (ResultSet r = p.executeQuery()) { if (!r.next()) return null; ObjectNode n = obj().put("tg_id", r.getLong(1)).put("username", r.getString(2)).put("password_enc", r.getString(3)).put("remind_on", r.getInt(6)).put("remind_min", r.getInt(7)); String t = r.getString(5); if (t != null) n.put("token", t); int c = r.getInt(4); if (!r.wasNull()) n.put("id_city", c); return n; } } }
  static void saveUser(long id, String tgUser, String username, String password, Integer city, String token) throws Exception { try (PreparedStatement p = db.prepareStatement("INSERT INTO users(tg_id, tg_username, username, password_enc, id_city, token, remind_on, remind_min) VALUES(?,?,?,?,?,?,1,15) ON CONFLICT(tg_id) DO UPDATE SET tg_username=excluded.tg_username, username=excluded.username, password_enc=excluded.password_enc, id_city=excluded.id_city, token=excluded.token")) { p.setLong(1, id); p.setString(2, tgUser); p.setString(3, username); p.setString(4, encrypt(password)); if (city == null) p.setNull(5, java.sql.Types.INTEGER); else p.setInt(5, city); p.setString(6, token); p.executeUpdate(); } }
  static String encrypt(String s) throws Exception { byte[] key = Arrays.copyOf(Base64.getDecoder().decode(req("ENCRYPTION_KEY")), 32); byte[] iv = new byte[12]; new SecureRandom().nextBytes(iv); Cipher c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv)); byte[] e = c.doFinal(s.getBytes(StandardCharsets.UTF_8)); byte[] all = new byte[iv.length + e.length]; System.arraycopy(iv, 0, all, 0, iv.length); System.arraycopy(e, 0, all, iv.length, e.length); return Base64.getEncoder().encodeToString(all); }
  static String decrypt(String s) throws Exception { byte[] all = Base64.getDecoder().decode(s); byte[] key = Arrays.copyOf(Base64.getDecoder().decode(req("ENCRYPTION_KEY")), 32); Cipher c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, Arrays.copyOfRange(all, 0, 12))); return new String(c.doFinal(Arrays.copyOfRange(all, 12, all.length)), StandardCharsets.UTF_8); }
  static String freshToken(JsonNode u) throws Exception { String t = login(u.path("username").asText(), decrypt(u.path("password_enc").asText()), u.has("id_city") ? u.path("id_city").asInt() : null); exec("UPDATE users SET token=? WHERE tg_id=?", t, u.path("tg_id").asLong()); return t; }
  static JsonNode day(long id, LocalDate d) throws Exception { String k = id + ":" + d; long now = System.currentTimeMillis(); if (CACHE.containsKey(k) && now - CACHE_AT.getOrDefault(k, 0L) < 600000) return CACHE.get(k); JsonNode u = user(id); if (u == null) throw new IllegalStateException("Сначала войди: /login"); String path = "/api/v2/schedule/operations/get-by-date?date_filter=" + d; JsonNode a; String t = u.path("token").asText(""); try { if (t.isBlank()) t = freshToken(u); a = api("GET", path, t, null); } catch (Exception e) { a = api("GET", path, freshToken(user(id)), null); } if (!a.isArray()) a = J.createArrayNode(); List<JsonNode> ls = new ArrayList<>(); a.forEach(ls::add); ls.sort(Comparator.comparing(x -> x.path("started_at").asText())); ArrayNode out = J.createArrayNode(); ls.forEach(out::add); CACHE.put(k, out); CACHE_AT.put(k, now); return out; }
  static String val(JsonNode n, String k, String fb) { JsonNode x = n.path(k); return x.isMissingNode() || x.isNull() || x.asText().isBlank() ? fb : x.asText(); }
  static String pick(JsonNode n, String... keys) { for (String k : keys) { String v = val(n, k, ""); if (!v.isBlank()) return v; } JsonNode t = n.path("teacher"); if (t.isObject()) for (String k : keys) { String v = val(t, k, ""); if (!v.isBlank()) return v; } return ""; }
  static String teacher(JsonNode l) { JsonNode t = l.path("teacher"); if (t.isTextual() && !t.asText().isBlank()) return t.asText(); String v = pick(l, "teacher_name", "teacher_full_name", "full_name", "fio", "name"); return v.isBlank() ? "—" : v; }
  static List<String> contacts(JsonNode l) { List<String> out = new ArrayList<>(); String[][] keys = {{"teacher_email", "email"}, {"teacher_phone", "телефон"}, {"teacher_contacts", "контакты"}, {"email", "email"}, {"phone", "телефон"}, {"contacts", "контакты"}}; List<JsonNode> src = new ArrayList<>(); src.add(l); if (l.path("teacher").isObject()) src.add(l.path("teacher")); for (JsonNode s : src) for (String[] kv : keys) { String v = val(s, kv[0], ""); if (!v.isBlank()) { String item = kv[1] + ": " + v; if (!out.contains(item)) out.add(item); } } return out; }
  static String url(JsonNode n) { String s = n.toString(); int i = s.indexOf("http"); while (i >= 0) { int e = i; while (e < s.length() && " \t\r\n<>\"".indexOf(s.charAt(e)) < 0) e++; String u = s.substring(i, e); while (u.endsWith(")") || u.endsWith(".") || u.endsWith(",")) u = u.substring(0, u.length() - 1); if (u.startsWith("http://") || u.startsWith("https://")) return u; i = s.indexOf("http", e); } return null; }
  static String dayText(LocalDate d, JsonNode a) { StringBuilder b = new StringBuilder("📅 " + WD[d.getDayOfWeek().getValue() - 1] + ", " + d.format(DAYF)); if (a.isEmpty()) return b + NL + (d.equals(LocalDate.now(TZ)) ? "На сегодня занятий нет" : d.equals(LocalDate.now(TZ).plusDays(1)) ? "На завтра занятий нет" : "Занятий нет"); for (JsonNode l : a) { b.append(NL).append(NL).append(val(l, "lesson", "?")).append(". ").append(time(val(l, "started_at", ""))).append("–").append(time(val(l, "finished_at", ""))).append("  ").append(val(l, "subject_name", "—")).append(NL).append("    👤 ").append(teacher(l)).append("  🚪 ").append(val(l, "room_name", "—")); String u = url(l); if (u != null) b.append(NL).append("    🔗 Онлайн-занятие: ").append(u); List<String> cs = contacts(l); if (!cs.isEmpty()) b.append(NL).append("    ✉️ ").append(String.join("; ", cs)); } b.append(NL).append(NL).append("Подробности пары — кнопкой под сообщением 👇"); return b.toString(); }
  static String time(String s) { return s.length() >= 5 ? s.substring(0, 5) : s; }
  static ObjectNode lessonMarkup(LocalDate d, JsonNode a) { ObjectNode k = obj(); ArrayNode rows = J.createArrayNode(); int i = 0; for (JsonNode l : a) { ArrayNode r = J.createArrayNode(); String t = val(l, "lesson", "?") + ". " + time(val(l, "started_at", "")) + " " + val(l, "subject_name", "Пара"); if (t.length() > 60) t = t.substring(0, 60); r.add(obj().put("text", t).put("callback_data", "les:" + d + ":" + i)); rows.add(r); i++; } k.set("inline_keyboard", rows); return k; }
  static void sendDay(long id, LocalDate d) throws Exception { JsonNode a = day(id, d); send(id, dayText(d, a), a.isEmpty() ? null : lessonMarkup(d, a)); }
  static String details(LocalDate d, JsonNode l) { StringBuilder b = new StringBuilder("📅 " + WD[d.getDayOfWeek().getValue() - 1] + ", " + d.format(DAYF) + NL + val(l, "lesson", "?") + ". " + time(val(l, "started_at", "")) + "–" + time(val(l, "finished_at", "")) + "  " + val(l, "subject_name", "—")); add(b, "Тип занятия", pick(l, "lesson_type", "type_name", "type", "kind", "form", "format")); add(b, "Преподаватель", teacher(l)); List<String> cs = contacts(l); if (!cs.isEmpty()) b.append(NL).append("Контакты преподавателя: ").append(String.join("; ", cs)); add(b, "Аудитория", val(l, "room_name", "")); add(b, "Корпус", pick(l, "building_name", "building", "corpus_name", "corpus", "campus", "address")); add(b, "Группа", pick(l, "group_name", "group")); String u = url(l); if (u != null) b.append(NL).append("🔗 Подключиться онлайн: ").append(u); add(b, "Тема", pick(l, "theme", "topic")); add(b, "Комментарий", pick(l, "comment", "comments", "description", "note", "notes")); add(b, "Домашнее задание", pick(l, "homework", "home_task")); return b.toString(); }
  static void add(StringBuilder b, String label, String v) { if (v != null && !v.isBlank()) b.append(NL).append(label).append(": ").append(v); }
  static void settings(long id) throws Exception { JsonNode u = user(id); if (u == null) { send(id, "Сначала войди: /login"); return; } boolean on = u.path("remind_on").asInt(1) == 1; ObjectNode k = obj(); ArrayNode rows = J.createArrayNode(); ArrayNode r = J.createArrayNode(); r.add(obj().put("text", on ? "🔕 Выключить уведомления" : "🔔 Включить уведомления").put("callback_data", on ? "notify:off" : "notify:on")); rows.add(r); k.set("inline_keyboard", rows); send(id, "⚙️ Настройки" + NL + NL + "Уведомления " + (on ? "включены 🔔" : "выключены 🔕") + NL + NL + "Когда уведомления включены, бот присылает:" + NL + "• расписание на день в 07:30" + NL + "• напоминание за " + u.path("remind_min").asInt(15) + " мин до пары" + NL + "• сообщение, если пару отменили, перенесли или изменили", k); }
  static void remind(long id, String text) throws Exception { JsonNode u = user(id); if (u == null) { send(id, "Сначала войди: /login"); return; } String[] p = text.split(" +"); String arg = p.length > 1 ? p[1].toLowerCase() : ""; if (arg.equals("off") || arg.equals("выкл") || arg.equals("0")) { exec("UPDATE users SET remind_on=0 WHERE tg_id=?", id); send(id, "Напоминания выключены 🔕 Включить: /remind on"); return; } if (arg.equals("on") || arg.equals("вкл")) exec("UPDATE users SET remind_on=1 WHERE tg_id=?", id); else if (!arg.isBlank()) { if (!isDigits(arg)) { send(id, "Укажи число минут от 1 до 120, например: /remind 15"); return; } int min = Integer.parseInt(arg); if (min < 1 || min > 120) { send(id, "Укажи число минут от 1 до 120, например: /remind 15"); return; } exec("UPDATE users SET remind_on=1, remind_min=? WHERE tg_id=?", min, id); } settings(id); }
  static List<Map<String, String>> snap(JsonNode lessons) { List<Map<String, String>> out = new ArrayList<>(); for (JsonNode l : lessons) { Map<String, String> v = new HashMap<>(); String start = time(val(l, "started_at", "")); v.put("id", val(l, "lesson", start)); v.put("start", start); v.put("end", time(val(l, "finished_at", ""))); v.put("subject", val(l, "subject_name", "—")); v.put("room", val(l, "room_name", "—")); v.put("teacher", teacher(l)); out.add(v); } return out; }
  static String shortV(Map<String, String> v) { return v.get("start") + "–" + v.get("end") + " «" + v.get("subject") + "», ауд. " + v.get("room"); }
  static List<String> diff(List<Map<String, String>> oldL, List<Map<String, String>> newL) { Map<String, Map<String, String>> om = new HashMap<>(), nm = new HashMap<>(); oldL.forEach(v -> om.put(v.get("id"), v)); newL.forEach(v -> nm.put(v.get("id"), v)); List<String> out = new ArrayList<>(); String[][] fields = {{"start", "начало"}, {"end", "конец"}, {"subject", "предмет"}, {"room", "аудитория"}, {"teacher", "преподаватель"}}; for (var e : om.entrySet()) { Map<String, String> n = nm.get(e.getKey()); if (n != null && !n.equals(e.getValue())) { List<String> ds = new ArrayList<>(); for (String[] f : fields) if (!e.getValue().get(f[0]).equals(n.get(f[0]))) ds.add(f[1] + ": " + e.getValue().get(f[0]) + " → " + n.get(f[0])); out.add("🔄 Пара " + e.getKey() + " (" + n.get("subject") + ") изменилась:" + NL + "    " + String.join(NL + "    ", ds)); } } List<String> removed = new ArrayList<>(), added = new ArrayList<>(); om.keySet().forEach(k -> { if (!nm.containsKey(k)) removed.add(k); }); nm.keySet().forEach(k -> { if (!om.containsKey(k)) added.add(k); }); for (String rk : new ArrayList<>(removed)) { String ak = null; for (String k : added) if (nm.get(k).get("subject").equals(om.get(rk).get("subject"))) ak = k; if (ak != null) { out.add("🔁 Пара перенесена: было " + shortV(om.get(rk)) + " → стало " + shortV(nm.get(ak))); removed.remove(rk); added.remove(ak); } } removed.forEach(k -> out.add("❌ Пара отменена: " + shortV(om.get(k)))); added.forEach(k -> out.add("➕ Добавлена пара: " + shortV(nm.get(k)))); return out; }
  static void notifyAllUsers() throws Exception { LocalDate today = LocalDate.now(TZ); try (Statement s = db.createStatement(); ResultSet r = s.executeQuery("SELECT tg_id, remind_min FROM users WHERE COALESCE(remind_on, 1)=1")) { List<long[]> users = new ArrayList<>(); while (r.next()) users.add(new long[]{r.getLong(1), r.getInt(2)}); for (long[] row : users) { long id = row[0]; int mins = (int) row[1]; try { notifyUser(id, mins, today); } catch (Exception e) { System.err.println("notify " + id + ": " + e.getMessage()); } } } exec("DELETE FROM sent_reminders WHERE d < ?", today.toString()); exec("DELETE FROM schedule_snapshots WHERE d < ?", today.toString()); }
  static void notifyUser(long id, int mins, LocalDate today) throws Exception { LocalDateTime now = LocalDateTime.now(TZ); LocalDate tomorrow = today.plusDays(1); JsonNode lessons = day(id, today); Map<LocalDate, JsonNode> days = new HashMap<>(); days.put(today, lessons); days.put(tomorrow, day(id, tomorrow)); for (var e : days.entrySet()) { List<Map<String, String>> sn = snap(e.getValue()); String nd = J.writeValueAsString(sn); String od = snapshot(id, e.getKey()); if (od != null && !od.equals(nd)) { List<String> ch = diff(J.readValue(od, List.class), sn); if (!ch.isEmpty()) send(id, "⚠️ Изменения в расписании на " + WD[e.getKey().getDayOfWeek().getValue() - 1] + ", " + e.getKey().format(DAYF) + ":" + NL + NL + String.join(NL + NL, ch)); } if (od == null || !od.equals(nd)) exec("INSERT INTO schedule_snapshots(tg_id, d, data) VALUES(?,?,?) ON CONFLICT(tg_id, d) DO UPDATE SET data=excluded.data", id, e.getKey().toString(), nd); } LocalTime t = now.toLocalTime(); if (!t.isBefore(LocalTime.of(7, 30)) && t.isBefore(LocalTime.of(10, 0)) && !sent(id, today, "morning")) { send(id, "☀️ Доброе утро! Расписание на сегодня:" + NL + NL + dayText(today, lessons), lessons.isEmpty() ? null : lessonMarkup(today, lessons)); mark(id, today, "morning"); } for (JsonNode l : lessons) { String st = val(l, "started_at", ""); if (st.length() < 5) continue; LocalDateTime start; try { start = LocalDateTime.of(today, LocalTime.parse(st.substring(0, 5))); } catch (Exception ex) { continue; } long left = Duration.between(now, start).toSeconds(); String key = val(l, "lesson", "") + "|" + st + "|" + val(l, "subject_name", ""); if (left > 0 && left <= mins * 60L && !sent(id, today, key)) { String u = url(l); send(id, "⏰ Через " + Math.max(1, (left + 59) / 60) + " мин начнётся пара!" + NL + NL + val(l, "lesson", "?") + ". " + time(st) + "–" + time(val(l, "finished_at", "")) + "  " + val(l, "subject_name", "—") + NL + "    👤 " + teacher(l) + "  🚪 " + val(l, "room_name", "—") + (u == null ? "" : NL + "    🔗 " + u)); mark(id, today, key); } } }
  static boolean sent(long id, LocalDate d, String k) throws Exception { try (PreparedStatement p = db.prepareStatement("SELECT 1 FROM sent_reminders WHERE tg_id=? AND d=? AND key=?")) { p.setLong(1, id); p.setString(2, d.toString()); p.setString(3, k); try (ResultSet r = p.executeQuery()) { return r.next(); } } }
  static void mark(long id, LocalDate d, String k) throws Exception { exec("INSERT OR IGNORE INTO sent_reminders VALUES(?,?,?)", id, d.toString(), k); }
  static String snapshot(long id, LocalDate d) throws Exception { try (PreparedStatement p = db.prepareStatement("SELECT data FROM schedule_snapshots WHERE tg_id=? AND d=?")) { p.setLong(1, id); p.setString(2, d.toString()); try (ResultSet r = p.executeQuery()) { return r.next() ? r.getString(1) : null; } } }
  static void exec(String sql, Object... args) throws Exception { try (PreparedStatement p = db.prepareStatement(sql)) { for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]); p.executeUpdate(); } }
}
