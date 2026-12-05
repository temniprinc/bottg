import { Container } from '@cloudflare/containers';
export class BotContainer extends Container {
  defaultPort = 8080;
  sleepAfter = 'never';
  constructor(ctx, env) {
    super(ctx, env);
    this.envVars = {
      BOT_TOKEN: env.BOT_TOKEN,
      TOP_APPLICATION_KEY: env.TOP_APPLICATION_KEY,
      BOT_WEBHOOK_SECRET: env.BOT_WEBHOOK_SECRET,
      ENCRYPTION_KEY: env.ENCRYPTION_KEY,
      REMINDER_TZ: 'Europe/Moscow',
      DATA_DIR: '/data'
    };
  }
}
export default {
  async fetch(request, env) { return env.BOT_CONTAINER.getByName('main').fetch(request); },
  async scheduled(event, env, ctx) { ctx.waitUntil(env.BOT_CONTAINER.getByName('main').fetch('http://container/__scheduled', { method: 'POST' })); }
};
