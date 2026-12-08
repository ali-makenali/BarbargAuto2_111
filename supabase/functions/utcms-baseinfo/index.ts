const cors = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, apikey, content-type",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
};

const supportedKinds = new Set([
  "goodTypes", "loadingTypes", "packingTypes", "goods", "provinceCities",
]);

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") {
    return new Response("ok", { headers: cors });
  }
  if (req.method !== "POST") {
    return Response.json(
      { error: "method_not_allowed" },
      { status: 405, headers: cors },
    );
  }

  try {
    const auth = req.headers.get("Authorization");
    if (!auth?.startsWith("Bearer ")) {
      return Response.json(
        { error: "unauthorized" },
        { status: 401, headers: cors },
      );
    }

    const body = await req.json();
    const kind = String(body.kind ?? "");
    if (!supportedKinds.has(kind)) {
      return Response.json(
        { error: "unsupported_base_info_kind" },
        { status: 400, headers: cors },
      );
    }

    return Response.json({
      error: "base_info_moved_to_official_app",
      message: "دریافت فهرست‌های رسمی از مسیر ورود راننده و داخل اپ باربرگ انجام می‌شود؛ این endpoint دیگر اعتبارنامه فنی سرویس را درخواست یا استفاده نمی‌کند.",
      kind,
      retired: true,
    }, { status: 410, headers: cors });
  } catch (error) {
    console.error("utcms-baseinfo retired endpoint", error);
    return Response.json(
      { error: "invalid_request", message: "درخواست معتبر نیست." },
      { status: 400, headers: cors },
    );
  }
});
