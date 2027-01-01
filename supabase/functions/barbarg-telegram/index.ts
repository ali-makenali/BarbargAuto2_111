type TelegramChat = { id: number; type: string };
type TelegramUser = { id: number; is_bot?: boolean };
type TelegramMessage = {
  text?: string;
  chat?: TelegramChat;
  from?: TelegramUser;
};
type TelegramUpdate = { update_id: number; message?: TelegramMessage };
type TelegramApiResponse<T = unknown> = {
  ok: boolean;
  result?: T;
  description?: string;
};

const json = (body: Record<string, unknown>, status = 200) =>
  Response.json(body, { status, headers: { "Cache-Control": "no-store" } });

async function telegramApi<T>(
  token: string,
  method: string,
  payload: Record<string, unknown> = {},
): Promise<T> {
  const response = await fetch("https://api.telegram.org/bot" + token + "/" + method, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(payload),
    signal: AbortSignal.timeout(12000),
  });

  const data = await response.json().catch(() => null) as TelegramApiResponse<T> | null;
  if (!response.ok || !data?.ok) {
    console.error("Telegram API request failed", method, response.status);
    throw new Error("Telegram API request failed");
  }
  return data.result as T;
}

// Telegram accepts A-Z, a-z, 0-9, underscore and hyphen for secret_token.
// Deriving it from the high-entropy bot token avoids storing a second secret.
async function deriveWebhookSecret(token: string): Promise<string> {
  const input = new TextEncoder().encode("barbarg-telegram-webhook-v1:" + token);
  const digest = await crypto.subtle.digest("SHA-256", input);
  return Array.from(new Uint8Array(digest))
    .map((byte) => byte.toString(16).padStart(2, "0"))
    .join("");
}

function constantTimeEqual(left: string, right: string): boolean {
  const a = new TextEncoder().encode(left);
  const b = new TextEncoder().encode(right);
  if (a.length !== b.length) return false;
  let difference = 0;
  for (let i = 0; i < a.length; i++) difference |= a[i] ^ b[i];
  return difference === 0;
}

const helpText = [
  "دستورهای ربات باربرگ:",
  "/status — وضعیت اتصال ربات",
  "/connect — وضعیت اتصال حساب",
  "/new — آماده‌سازی درخواست صدور",
  "/issue — شروع صدور",
  "/cancel — لغو درخواست جاری",
  "",
  "نکته امنیتی: کد ملی، رمز عبور، رمز یک‌بارمصرف و اطلاعات ورود را در تلگرام ارسال نکن.",
].join("\n");

async function answerMessage(token: string, message: TelegramMessage): Promise<void> {
  const chat = message.chat;
  const sender = message.from;
  if (!chat || chat.type !== "private" || !sender || sender.is_bot) return;

  const text = (message.text ?? "").trim();
  if (!text.startsWith("/")) return;

  const firstToken = text.split(/\s+/, 1)[0];
  const command = firstToken.replace(/^\/+/, "").split("@", 1)[0].toLowerCase();

  let reply: string;
  switch (command) {
    case "start":
      reply = [
        "سلام. ربات مدیریت باربرگ به تلگرام متصل شده است.",
        "",
        "دریافت پیام و پاسخ‌گویی ربات فعال است.",
        "اتصال امن حساب باربرگ و اجرای واقعی صدور از تلگرام هنوز فعال نشده است.",
        "",
        "برای دیدن دستورها /help را بفرست.",
        "اطلاعات ورود و کدهای تأیید را در تلگرام ارسال نکن.",
      ].join("\n");
      break;
    case "help":
      reply = helpText;
      break;
    case "status":
      reply = [
        "وضعیت ربات: متصل به تلگرام",
        "وضعیت دریافت پیام: فعال",
        "اتصال حساب باربرگ: هنوز راه‌اندازی نشده",
        "اجرای صدور از تلگرام: غیرفعال",
        "",
        "هیچ درخواست صدوری با این دستور ایجاد یا ارسال نشده است.",
      ].join("\n");
      break;
    case "connect":
      reply = [
        "پیوند امن حساب هنوز تکمیل نشده است.",
        "برای جلوگیری از دسترسی غیرمجاز، فعلاً کد ملی، رمز یا کد تأیید درخواست نمی‌کنم.",
        "پس از پیاده‌سازی پیوند هویت معتبر بین اپ و سرور، این بخش فعال می‌شود.",
      ].join("\n");
      break;
    case "new":
    case "issue":
      reply = [
        "شروع صدور از تلگرام هنوز فعال نیست.",
        "ورود رسمی راننده و وضعیت تأیید سامانه در حال حاضر به اپ روی گوشی وابسته است و هنوز به یک نشست سروریِ معتبر و قابل‌استفاده از تلگرام متصل نشده است.",
        "این دستور هیچ بارنامه‌ای ایجاد یا صادر نمی‌کند.",
      ].join("\n");
      break;
    case "cancel":
      reply = "در حال حاضر عملیات صدوری از طریق این ربات آغاز نشده است؛ چیزی برای لغو وجود ندارد.";
      break;
    default:
      reply = "این دستور شناخته نشد. برای دیدن راهنما /help را بفرست.";
  }

  await telegramApi(token, "sendMessage", {
    chat_id: chat.id,
    text: reply,
    disable_web_page_preview: true,
  });
}

Deno.serve(async (req: Request) => {
  const url = new URL(req.url);
  const token = Deno.env.get("TELEGRAM_BOT_TOKEN");

  if (req.method === "GET" && url.pathname.endsWith("/setup")) {
    if (!token) {
      return json({ ok: false, error: "telegram_bot_token_not_configured" }, 503);
    }

    const supabaseUrl = Deno.env.get("SUPABASE_URL");
    if (!supabaseUrl) {
      return json({ ok: false, error: "supabase_url_not_configured" }, 503);
    }

    try {
      const webhookUrl = supabaseUrl.replace(/\/+$/, "") +
        "/functions/v1/barbarg-telegram";
      const secretToken = await deriveWebhookSecret(token);

      await telegramApi<boolean>(token, "setWebhook", {
        url: webhookUrl,
        secret_token: secretToken,
        allowed_updates: ["message"],
        max_connections: 10,
        drop_pending_updates: false,
      });

      const info = await telegramApi<{ url?: string; pending_update_count?: number }>(
        token,
        "getWebhookInfo",
      );
      if (info.url !== webhookUrl) {
        return json({ ok: false, error: "webhook_verification_failed" }, 502);
      }

      return json({
        ok: true,
        configured: true,
        webhook_url: webhookUrl,
        pending_updates: info.pending_update_count ?? 0,
        note: "The webhook secret is not returned.",
      });
    } catch {
      return json({ ok: false, error: "webhook_setup_failed" }, 502);
    }
  }

  if (req.method === "GET") {
    return json({
      ok: true,
      service: "barbarg-telegram",
      webhook: "ready",
      setup_path: "/setup",
    });
  }

  if (req.method !== "POST") {
    return json({ ok: false, error: "method_not_allowed" }, 405);
  }

  if (!token) {
    return json({ ok: false, error: "telegram_bot_token_not_configured" }, 503);
  }

  try {
    const expectedSecret = await deriveWebhookSecret(token);
    const receivedSecret = req.headers.get("X-Telegram-Bot-Api-Secret-Token") ?? "";
    if (!constantTimeEqual(receivedSecret, expectedSecret)) {
      return json({ ok: false, error: "unauthorized_webhook" }, 401);
    }

    const contentLength = Number(req.headers.get("content-length") ?? "0");
    if (contentLength > 1_000_000) {
      return json({ ok: false, error: "payload_too_large" }, 413);
    }

    const update = await req.json() as TelegramUpdate;
    if (update?.message) {
      await answerMessage(token, update.message);
    }

    return json({ ok: true });
  } catch {
    return json({ ok: false, error: "webhook_processing_failed" }, 502);
  }
});
