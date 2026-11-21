<div dir="rtl">

# سرور لایسنس و به‌روزرسانی ویراپِی

این سرور لایسنس‌ها را فعال می‌کند و به‌روزرسانی برنامه را از Releases خصوصی گیت‌هاب می‌رساند. توکن گیت‌هاب فقط روی سرور است و هرگز به برنامه داده نمی‌شود.

- دامنهٔ تولید هنوز انتخاب نشده است و در راهنما با `<DOMAIN>` آمده. Apache درخواست‌ها را به `127.0.0.1:8093` می‌فرستد.
- راهنمای کامل راه‌اندازی: [`deploy/DEPLOY.fa.md`](deploy/DEPLOY.fa.md). فایل‌های سرویس systemd، نمونهٔ تنظیمات و قالب vhost آپاچی (`virapay.conf.example`) هم در همان پوشه‌اند.

## اجرای محلی برای توسعه

```bash
python3 -m venv .venv
.venv/bin/pip install -r requirements.txt
python3 gen_keys.py                 # private.pem می‌سازد و کلید عمومی را چاپ می‌کند؛ commit نکنید
export ADMIN_TOKEN='a-long-random-secret'
python3 server.py                   # فقط برای توسعه، روی 127.0.0.1:8093
python3 -m unittest test_server test_update -v
```

## مسیرها

- `POST /activate`: فعال‌سازی لایسنس روی یک دستگاه
- `GET /update/latest`: با سرآیندهای `X-Device` و `X-License`. لایسنس همیشه لازم است: باید فعال، لغونشده و ثبت‌شده روی همان دستگاه باشد.
- `GET /update/download?t=...`: لینک موقت امضاشده با HMAC (پیش‌فرض ۳۰۰ ثانیه) که فایل APK را مستقیم از سرور می‌فرستد.
- `POST /admin/create`، `POST /admin/reset`، `POST /admin/revoke` و `GET /admin/list`: با سرآیند `X-Admin-Token`

## متغیرهای محیطی

| متغیر | لازم؟ | توضیح |
|---|---|---|
| `ADMIN_TOKEN` | بله | رمز APIهای مدیریت |
| `LICENSE_DB` | بله | مسیر پایدار `licenses.db` |
| `LICENSE_PRIVATE_KEY` | بله | مسیر `private.pem` |
| `VIRAPAY_UPDATE_GITHUB_TOKEN` | بله | توکن fine-grained فقط‌خواندنی (Contents و Metadata) برای `silent4time/ViraPay` |
| `UPDATE_LINK_SECRET` | بله | کلید ثابت امضای لینک‌ها. اگر خالی باشد، با هر راه‌اندازی عوض می‌شود. |
| `VIRAPAY_UPDATE_REPO` | خیر | پیش‌فرض `silent4time/ViraPay` |
| `UPDATE_LINK_TTL` | خیر | ثانیه، پیش‌فرض ۳۰۰ |
| `UPDATE_CACHE_TTL` | خیر | ثانیه، پیش‌فرض ۶۰۰ |
| `UPDATE_RATE_PER_MIN` | خیر | سقف درخواست هر IP در دقیقه، پیش‌فرض ۳۰ |
| `UPDATE_RATE_PER_LICENSE_HOUR` | خیر | سقف درخواست هر لایسنس یا دستگاه در ساعت، پیش‌فرض ۲۰ |
| `RATE_LIMIT_PER_MIN` | خیر | سقف درخواست فعال‌سازی هر IP، پیش‌فرض ۲۰ |
| `HOST` و `PORT` | خیر | فقط برای اجرای مستقیم؛ پیش‌فرض `127.0.0.1:8093` |

- IP کاربر فقط از سرآیند `X-Real-IP` خوانده می‌شود، آن هم وقتی درخواست از خود سرور (`127.0.0.1`) آمده باشد. به `X-Forwarded-For` اعتماد نمی‌شود.
- `UPDATE_REQUIRE_LICENSE` دیگر وجود ندارد و لایسنس را نمی‌شود خاموش کرد.
- `private.pem`، `licenses.db` و فایل env را هرگز commit نکنید.

</div>
