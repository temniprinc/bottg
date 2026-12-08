## Суть проекта

Студенты Top Academy смотрят расписание в личном кабинете на сайте journal.top-academy.ru. Открывать его каждый раз неудобно, а об отменах и переносах пар часто узнают в последний момент.

Telegram-бот решает эту проблему. Студент один раз входит в бота под своим логином и паролем от журнала. Бот запоминает вход по Telegram ID и дальше показывает только его личное расписание. Чужие кабинеты бот не показывает, повторный `/start` вход не сбрасывает.

Бот не просто показывает расписание, а помогает не пропустить пары:

- утром в 07:30 присылает расписание на день;
- за 15 минут до пары напоминает о ней, с предметом и аудиторией;
- сообщает, если пару отменили, добавили, перенесли или изменили время, аудиторию или преподавателя. Уведомление получает только тот студент, кого это касается.

**Целевая аудитория:** студенты Top Academy.
**Безопасность:** пароли хранятся в зашифрованном виде (AES-GCM). Команда `/logout` удаляет данные пользователя из бота.

## Запуск (бесплатный вариант: Cloudflare Workers + D1)

### Что понадобится

- аккаунт [Cloudflare](https://dash.cloudflare.com) (бесплатного тарифа достаточно);
- Telegram-аккаунт и бот, созданный через [@BotFather](https://t.me/BotFather);
- Node.js 18+ и npm.

### 1. Получите токен бота

1. Откройте в Telegram [@BotFather](https://t.me/BotFather) и отправьте `/newbot`.
2. Задайте имя и username бота.
3. Сохраните выданный токен.

### 2. Склонируйте репозиторий и установите Wrangler

```bash
git clone https://github.com/temniprinc/bottg.git
cd bottg
npm install -g wrangler
wrangler login
```

### 3. Создайте базу D1 и таблицы

```bash
wrangler d1 create <имя-базы>
```

Команда выведет `database_id`. Впишите его в `wrangler-free.toml` в секцию `[[d1_databases]]`. Затем создайте таблицы из `schema.sql`:

```bash
wrangler d1 execute <имя-базы> --remote --file=schema.sql --config wrangler-free.toml
```

### 4. Задайте секреты

Сверьте названия с `worker-free.js`.

```bash
wrangler secret put BOT_TOKEN --config wrangler-free.toml
wrangler secret put ENCRYPTION_KEY --config wrangler-free.toml
wrangler secret put WEBHOOK_SECRET --config wrangler-free.toml
```

- `BOT_TOKEN`: токен от BotFather.
- `ENCRYPTION_KEY`: случайный ключ для шифрования паролей (AES-GCM). Сгенерировать можно так: `openssl rand -base64 32`. Не теряйте его и не публикуйте: без него сохранённые пароли не расшифровать.
- `WEBHOOK_SECRET`: любая случайная строка для проверки запросов от Telegram.

### 5. Задеплойте Worker

```bash
wrangler deploy --config wrangler-free.toml
```

После деплоя Wrangler покажет адрес вида `https://<имя>.<аккаунт>.workers.dev`. Cron-триггер (проверка уведомлений раз в минуту) настраивается в `wrangler-free.toml` и включится автоматически.

### 6. Подключите webhook Telegram

```bash
curl "https://api.telegram.org/bot<BOT_TOKEN>/setWebhook?url=https://<имя>.<аккаунт>.workers.dev/&secret_token=<WEBHOOK_SECRET>"
```

Путь в `url` сверьте с обработчиком в `worker-free.js`.

### 7. Проверьте

Откройте бота в Telegram, отправьте `/start`, затем `/login` и введите данные от журнала. После входа кнопка «Сегодня» покажет расписание.

### Просмотр логов

```bash
wrangler tail --config wrangler-free.toml
```

### Java-версия (Cloudflare Containers)

Альтернативная версия на Java 21 лежит в `src/main/java/bot/Main.java`. Она запускается через `wrangler.toml` и `Dockerfile` и требует платный тариф Workers Paid. Для обычного использования достаточно бесплатного варианта выше.
