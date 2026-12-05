# Java-версия бота для Cloudflare Containers

Java-приложение на Java 21 запускается в Cloudflare Container, а не в обычном Worker: Workers не запускают JVM. Worker только проксирует Telegram webhook и ежеминутный Cron Trigger в контейнер.

Переменные окружения контейнера: BOT_TOKEN, TOP_APPLICATION_KEY, BOT_WEBHOOK_SECRET, ENCRYPTION_KEY (32 байта в Base64 для AES-GCM), REMINDER_TZ (по умолчанию Europe/Moscow), DATA_DIR=/data.

К /data нужно подключить persistent volume контейнера: там лежит SQLite-база users.db. Секреты задаются через Cloudflare secrets, а не в репозитории. Нужен аккаунт с доступом к Cloudflare Containers.

Локальная проверка: docker build -t schedule-bot . и docker run с пробросом порта 8080, секретами и volume на /data. После деплоя webhook Telegram ставится на https://ваш-домен/telegram с secret_token равным BOT_WEBHOOK_SECRET.

Cron Trigger дёргает контейнер каждую минуту: утреннее расписание в 07:30, напоминание за 15 минут без повторов, уведомления об изменениях на сегодня и завтра. Логика спринтов 1-3 (вход, расписание, онлайн-ссылки, подробности пары, настройки) сохраняется.
