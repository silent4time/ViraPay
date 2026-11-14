# سرور لایسنس و به‌روزرسانی ویراپِی

پیاده‌سازی مرجع برای فعال‌سازی لایسنس و پروکسی به‌روزرسانی از Releases خصوصی گیت‌هاب. توکن گیت‌هاب هرگز به برنامه داده نمی‌شود.

این پوشه یک میزبان HTTPS مشخص نمی‌کند؛ آدرس تولید را خودتان انتخاب کنید و همان را هنگام بیلد برنامه در `VIRAPAY_LICENSE_SERVER_URL` بگذارید.

## راه‌اندازی محلی

```bash
python3 -m venv .venv
.venv/bin/pip install -r requirements.txt
python3 gen_keys.py                 # private.pem می‌سازد و کلید عمومی را چاپ می‌کند (این فایل‌ها را commit نکنید)
export ADMIN_TOKEN='a-long-random-secret'
python3 server.py                   # روی 127.0.0.1:8080 گوش می‌دهد؛ حتماً HTTPS را با nginx یا Caddy جلو بگذارید
python3 -m unittest test_server test_update -v
```

ساخت کلید لایسنس:

```bash
curl -X POST -H "X-Admin-Token: $ADMIN_TOKEN" -H 'Content-Type: application/json' \
  -d '{"count":5,"note":"batch1"}' http://127.0.0.1:8080/admin/create
```

آزاد کردن کلید برای دستگاه جدید: `POST /admin/reset {"key":"XXXX-XXXX-XXXX-XXXX"}`.

`private.pem` و `licenses.db` را از git بیرون نگه دارید. همیشه روی HTTPS سرو کنید.

## به‌روزرسانی (پیش‌فرض: لایسنس الزامی است)

- `GET /update/latest` با سرآیندهای `X-Device` و `X-License`
- `GET /update/download?t=...` لینک کوتاه‌مدت HMAC (پیش‌فرض ۶۰۰ ثانیه)
- `UPDATE_REQUIRE_LICENSE` پیش‌فرض `1` است

متغیرهای محیطی سرور (مقادیر را در شل یا فایل محیط بگذارید، نه در مخزن):

- `VIRAPAY_UPDATE_GITHUB_TOKEN` یا `GITHUB_TOKEN` — توکن ریزدانه‌دار گیت‌هاب، فقط خواندن Contents مخزن `silent4time/ViraPay`
- `VIRAPAY_UPDATE_REPO` — پیش‌فرض `silent4time/ViraPay`
- `UPDATE_LINK_SECRET` — راز پایدار برای امضای لینک دانلود (اگر خالی باشد هر بار راه‌اندازی عوض می‌شود و لینک‌های قبلی از کار می‌افتند)
- `UPDATE_REQUIRE_LICENSE` — پیش‌فرض `1`
- `UPDATE_LINK_TTL` — ثانیه، پیش‌فرض `600`
- `UPDATE_CACHE_TTL` — ثانیه، پیش‌فرض `600`
- `UPDATE_RATE_PER_MIN` — سقف درخواست هر IP در دقیقه، پیش‌فرض `30`
- `UPDATE_RATE_PER_LICENSE_HOUR` — سقف هر لایسنس در ساعت، پیش‌فرض `20`
- `ADMIN_TOKEN`
- `LICENSE_DB` و `LICENSE_PRIVATE_KEY` — مسیر پایدار `licenses.db` و `private.pem`
- `PORT` — پیش‌فرض `8080` (فقط روی localhost)

پس از `gen_keys.py`، کلید عمومی چاپ‌شده را هنگام بیلد برنامه در `VIRAPAY_LICENSE_PUBLIC_KEY` بگذارید. کلید خصوصی را فقط روی سرور نگه دارید.
