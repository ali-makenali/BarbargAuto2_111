# Barbarg Telegram webhook

This Edge Function connects the private Telegram bot `@Barbarg_ManagerBot` to the Barbarg backend.

## Runtime secrets

- `TELEGRAM_BOT_TOKEN` must be configured in Supabase Edge Function Secrets. Never put it in this repository, an APK, or a chat message.
- No second webhook secret is required. The function derives a Telegram-compatible webhook secret using SHA-256 from the bot token at runtime. It never logs or returns that value.

## Deployment

Deploy this function with JWT verification disabled because Telegram does not send Supabase JWTs. The handler authenticates every incoming webhook request by validating Telegram's `X-Telegram-Bot-Api-Secret-Token` header.

The function's `GET /setup` route registers one fixed webhook URL for this project and verifies it with Telegram's `getWebhookInfo` method. It cannot accept a caller-supplied destination URL. Repeating the setup call only reasserts the same endpoint.

## Supported commands

- `/start`, `/help`, `/status`, `/connect`, `/new`, `/issue`, `/cancel`

The bot currently provides connectivity and setup status only. It does not create, submit, or issue transport documents. The Android app's official-driver login is currently local to the device; a trusted server-side identity/session link has not been implemented. Do not claim that a Telegram command issued a document until that separate integration exists and is verified.

The bot only responds in private chats. It does not request or store national codes, passwords, one-time codes, or official-app credentials.
