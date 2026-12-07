import { createClient } from "npm:@supabase/supabase-js@2";

const cors = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, apikey, content-type",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
};

const schema = {
  type: "object",
  additionalProperties: false,
  properties: {
    intent: {
      type: "string",
      enum: ["prepare_issuance", "explain_error", "general", "unknown"],
    },
    reply: { type: "string" },
    extracted: {
      type: "object",
      additionalProperties: false,
      properties: {
        sender_first_name: { type: ["string", "null"] },
        sender_last_name: { type: ["string", "null"] },
        receiver_first_name: { type: ["string", "null"] },
        receiver_last_name: { type: ["string", "null"] },
        cargo_name: { type: ["string", "null"] },
        packing_type: { type: ["string", "null"] },
        weight_kg: { type: ["number", "null"] },
        quantity: { type: ["number", "null"] },
        cargo_value_irr: { type: ["number", "null"] },
        origin: { type: ["string", "null"] },
        destination: { type: ["string", "null"] },
      },
      required: [
        "sender_first_name",
        "sender_last_name",
        "receiver_first_name",
        "receiver_last_name",
        "cargo_name",
        "packing_type",
        "weight_kg",
        "quantity",
        "cargo_value_irr",
        "origin",
        "destination",
      ],
    },
    missing_fields: {
      type: "array",
      items: { type: "string" },
    },
    next_action: {
      type: "string",
      enum: [
        "none",
        "complete_sender",
        "complete_receiver",
        "complete_cargo",
        "complete_route",
        "review_draft",
      ],
    },
    requires_confirmation: { type: "boolean" },
  },
  required: [
    "intent",
    "reply",
    "extracted",
    "missing_fields",
    "next_action",
    "requires_confirmation",
  ],
};

function jsonError(error: string, message: string, status: number) {
  return Response.json({ error, message }, { status, headers: cors });
}

function extractOutputText(response: any): string {
  for (const item of response?.output ?? []) {
    if (item?.type !== "message") continue;
    for (const content of item?.content ?? []) {
      if (content?.type === "output_text" && typeof content.text === "string") {
        return content.text;
      }
    }
  }
  return "";
}

async function makeReport(supabase: any) {
  const since = new Date(Date.now() - 24 * 60 * 60 * 1000).toISOString();
  const { data, error } = await supabase
    .from("bol_issuances")
    .select("status,error_code,created_at")
    .gte("created_at", since)
    .order("created_at", { ascending: false })
    .limit(500);

  if (error) {
    console.error("assistant report query failed", error.message);
    return jsonError("report_query_failed", "خواندن سوابق گزارش ناموفق بود.", 500);
  }

  const rows = data ?? [];
  const counts: Record<string, number> = {};
  const errors: Record<string, number> = {};
  for (const row of rows) {
    const status = String(row.status ?? "UNKNOWN");
    counts[status] = (counts[status] ?? 0) + 1;
    if (status === "FAILED") {
      const label = String(row.error_code || "OTHER_FAILURE").slice(0, 80);
      errors[label] = (errors[label] ?? 0) + 1;
    }
  }

  const completed = (counts.ISSUED ?? 0) + (counts.FAILED ?? 0);
  const successRate = completed > 0
    ? Math.round(((counts.ISSUED ?? 0) / completed) * 1000) / 10
    : 0;

  const commonErrors = Object.entries(errors)
    .map(([label, count]) => ({ label, count }))
    .sort((a, b) => b.count - a.count)
    .slice(0, 5);

  return Response.json({
    action: "report_24h",
    window_hours: 24,
    total: rows.length,
    counts,
    success_rate: successRate,
    common_errors: commonErrors,
    truncated: rows.length === 500,
  }, { headers: cors });
}

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") {
    return new Response("ok", { headers: cors });
  }
  if (req.method !== "POST") {
    return jsonError("method_not_allowed", "فقط درخواست POST پشتیبانی می‌شود.", 405);
  }

  try {
    const authorization = req.headers.get("Authorization");
    if (!authorization?.startsWith("Bearer ")) {
      return jsonError("unauthorized", "نشست معتبر ارسال نشده است.", 401);
    }

    const supabaseUrl = Deno.env.get("SUPABASE_URL");
    const publishable = Deno.env.get("SUPABASE_ANON_KEY")
      ?? Deno.env.get("SUPABASE_PUBLISHABLE_KEY")
      ?? JSON.parse(Deno.env.get("SUPABASE_PUBLISHABLE_KEYS") ?? "{}").default;

    if (!supabaseUrl || !publishable) {
      return jsonError("supabase_environment_incomplete", "تنظیمات اتصال سرور کامل نیست.", 500);
    }

    const supabase = createClient(supabaseUrl, publishable, {
      global: { headers: { Authorization: authorization } },
      auth: { persistSession: false, autoRefreshToken: false },
    });

    const { data: userData, error: userError } = await supabase.auth.getUser();
    if (userError || !userData.user) {
      return jsonError("invalid_session", "نشست کاربر معتبر نیست.", 401);
    }

    const body = await req.json();
    const action = String(body.action ?? "");

    if (action === "report_24h") {
      return await makeReport(supabase);
    }
    if (action !== "interpret") {
      return jsonError("unsupported_action", "عملیات دستیار پشتیبانی نمی‌شود.", 400);
    }

    const message = String(body.message ?? "").trim();
    if (!message || message.length > 1200) {
      return jsonError("invalid_message", "پیام باید بین ۱ تا ۱۲۰۰ نویسه باشد.", 400);
    }

    const apiKey = Deno.env.get("OPENAI_API_KEY");
    if (!apiKey) {
      return jsonError(
        "openai_api_key_not_configured",
        "کلید دسترسی هوش مصنوعی در Secrets سرور تنظیم نشده است.",
        503,
      );
    }

    const model = Deno.env.get("OPENAI_MODEL") || "gpt-6.2-sol";
    const prompt = [
      "تو دستیار عملیاتی فارسی‌زبان سامانه باربرگ هستی.",
      "وظیفه تو فهم پیام، استخراج فقط اطلاعاتی که صریحاً نوشته شده، تشخیص نقص و پیشنهاد گام بعدی است.",
      "هیچ مقداری را حدس نزن و داده ناقص را کامل‌شده اعلام نکن.",
      "کد ملی، رمز عبور، رمز یک‌بارمصرف، کلید API یا اعتبارنامه فنی را درخواست یا استخراج نکن.",
      "شماره موبایل و اطلاعات احراز هویت را از کاربر در چت نخواه؛ این داده‌ها باید فقط در فرم امن خود برنامه وارد شوند.",
      "هرگز ادعا نکن بارنامه صادر یا ذخیره شده است. این endpoint فقط تحلیل می‌کند و اجازه اجرای عملیات ندارد.",
      "برای شروع صدور، همیشه تأیید صریح کاربر را لازم بدان و requires_confirmation را true قرار بده.",
      "پاسخ و missing_fields را به فارسی روشن و کوتاه بنویس.",
      "اگر پیام درباره خطا است، آن را توضیح بده و از جعل علت قطعی خودداری کن.",
      "اگر اطلاعات حمل است، فیلدهای شناخته‌شده را در extracted قرار بده؛ بقیه را null بگذار.",
    ].join("\n");

    const openAiResponse = await fetch("https://api.openai.com/v1/responses", {
      method: "POST",
      headers: {
        "Authorization": `Bearer ${apiKey}`,
        "Content-Type": "application/json",
      },
      body: JSON.stringify({
        model,
        instructions: prompt,
        input: [{ role: "user", content: message }],
        text: {
          format: {
            type: "json_schema",
            name: "barbarg_assistant_analysis",
            strict: true,
            schema,
          },
        },
        max_output_tokens: 900,
        store: false,
      }),
      signal: AbortSignal.timeout(35000),
    });

    if (!openAiResponse.ok) {
      const errorText = await openAiResponse.text();
      console.error("OpenAI response error", openAiResponse.status, errorText.slice(0, 500));
      return jsonError(
        "openai_request_failed",
        `درخواست هوش مصنوعی با خطای HTTP ${openAiResponse.status} روبه‌رو شد.`,
        502,
      );
    }

    const raw = await openAiResponse.json();
    const outputText = extractOutputText(raw);
    if (!outputText) {
      return jsonError("empty_model_response", "پاسخ ساختاریافته‌ای از مدل دریافت نشد.", 502);
    }

    let analysis: any;
    try {
      analysis = JSON.parse(outputText);
    } catch {
      return jsonError("invalid_model_json", "قالب پاسخ هوش مصنوعی معتبر نبود.", 502);
    }

    analysis.requires_confirmation = true;
    return Response.json({
      action: "interpret",
      model,
      analysis,
      executed: false,
    }, { headers: cors });
  } catch (error) {
    console.error("barbarg-assistant error", error);
    return jsonError("request_failed", "ارتباط با دستیار هوشمند ناموفق بود.", 502);
  }
});
