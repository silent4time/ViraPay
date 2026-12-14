<div dir="rtl" style="font-family: Vazirmatn, sans-serif">

# راهنمای راه‌اندازی سرور لایسنس و به‌روزرسانی ویراپی

این سرور دیگر بخشی از جریان کار ویراپی نیست و منسوخ است. لایسنس، تأیید خرید و پیام از خود ویراپی پرو می‌گذرد. شرح در [docs/ARCHITECTURE.fa.md](../../docs/ARCHITECTURE.fa.md). متن پایین فقط برای نصب قدیمی مانده است و بدون دستور جداگانهٔ صاحب پروژه اجرا نمی‌شود.

این راهنما فقط برای اجرا به‌دست صاحب سرور یا با تأیید صریح او است. هیچ‌کدام از این مرحله‌ها خودکار اجرا نمی‌شود.

- آدرس عمومی: `https://<DOMAIN>`. دامنه هنوز انتخاب نشده است. هر جا `<DOMAIN>` آمده، دامنهٔ انتخاب‌شده را بگذارید.
- سرویس فقط روی `127.0.0.1:8093` گوش می‌دهد و Apache درخواست‌های HTTPS را به آن می‌رساند.
- توکن گیت‌هاب فقط روی سرور و داخل `/etc/virapay-server.env` می‌ماند و هرگز داخل برنامه قرار نمی‌گیرد.
- برای دریافت به‌روزرسانی، لایسنس فعال و لغونشده که روی همان گوشی ثبت شده باشد لازم است.

## قبل از شروع

۱. مطمئن شوید پورت ۸۰۹۳ آزاد است. اگر خروجی چیزی نشان داد، پورت دیگری انتخاب کنید و آن را در فایل سرویس و فایل Apache عوض کنید:

```bash
ss -ltn | grep ':8093' || echo "8093 آزاد است"
```

۲. رکورد DNS دامنهٔ `<DOMAIN>` باید به IP همین سرور، یعنی سرور nvpanel با نشانی `141.11.32.201`، اشاره کند. ساخت این رکورد تأیید جداگانهٔ صاحب دامنه را لازم دارد. به هیچ رکوردی که به `46.102.130.48` اشاره می‌کند دست نزنید.

۳. روی این سرور `apt upgrade` یا `reboot` اجرا نکنید و Apache را restart نکنید؛ فقط `reload`.

## ۱. کاربر و پوشه‌ها

```bash
sudo adduser --system --group --home /opt/virapay-server virapay
sudo mkdir -p /opt/virapay-server/data
sudo cp server.py gen_keys.py requirements.txt /opt/virapay-server/
sudo python3 -m venv /opt/virapay-server/venv
sudo /opt/virapay-server/venv/bin/pip install -r /opt/virapay-server/requirements.txt
sudo chown -R virapay:virapay /opt/virapay-server
sudo chmod 700 /opt/virapay-server/data
```

## ۲. ساخت کلیدها با gen_keys.py

```bash
cd /opt/virapay-server/data
sudo -u virapay /opt/virapay-server/venv/bin/python ../gen_keys.py
sudo chmod 600 /opt/virapay-server/data/private.pem
```

- فایل `private.pem` کلید خصوصی است و فقط روی سرور می‌ماند.
- کلید عمومی‌ای که چاپ می‌شود راز نیست. آن را موقع ساخت برنامه با `-PVIRAPAY_LICENSE_PUBLIC_KEY=...` می‌دهیم.

## ۳. ساخت توکن فقط‌خواندنی گیت‌هاب

در گیت‌هاب به مسیر Settings ← Developer settings ← Personal access tokens ← Fine-grained tokens بروید و Generate new token را بزنید:

- **Resource owner:** `silent4time`
- **Repository access:** Only select repositories ← فقط `silent4time/ViraPay`
- **Repository permissions:** `Contents` = Read-only و `Metadata` = Read-only. بقیهٔ دسترسی‌ها را روی No access بگذارید.
- **Expiration:** یک تاریخ مشخص، مثلاً ۹۰ روز، و یادآوری برای تمدید.

توکن را جایی جز فایل تنظیمات سرور ننویسید و در چت هم نفرستید.

## ۴. فایل تنظیمات (متغیرهای محیطی)

```bash
sudo install -m 600 -o root -g root virapay-server.env.example /etc/virapay-server.env
sudo nano /etc/virapay-server.env
```

برای مقدارهای تصادفی از `openssl rand -hex 32` استفاده کنید.

| متغیر | توضیح |
|---|---|
| `ADMIN_TOKEN` | رمز APIهای مدیریت (ساخت، ریست و لغو لایسنس) |
| `LICENSE_DB` | مسیر پایگاه‌داده، مثلاً `/opt/virapay-server/data/licenses.db` |
| `LICENSE_PRIVATE_KEY` | مسیر `private.pem` |
| `VIRAPAY_UPDATE_GITHUB_TOKEN` | توکن فقط‌خواندنی مرحلهٔ ۳ |
| `VIRAPAY_UPDATE_REPO` | `silent4time/ViraPay` |
| `UPDATE_LINK_SECRET` | کلید امضای لینک‌های موقت دانلود |
| `UPDATE_LINK_TTL` | عمر لینک دانلود به ثانیه (پیش‌فرض ۳۰۰) |
| `UPDATE_CACHE_TTL` | مدت نگه‌داری اطلاعات آخرین نسخه به ثانیه (پیش‌فرض ۶۰۰) |
| `UPDATE_RATE_PER_MIN` | سقف درخواست به‌روزرسانی برای هر IP در دقیقه (پیش‌فرض ۳۰) |
| `UPDATE_RATE_PER_LICENSE_HOUR` | سقف درخواست برای هر لایسنس در ساعت (پیش‌فرض ۲۰) |
| `RATE_LIMIT_PER_MIN` | سقف درخواست فعال‌سازی برای هر IP در دقیقه (پیش‌فرض ۲۰) |

## ۵. سرویس systemd

```bash
sudo cp virapay-server.service /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now virapay-server
systemctl status virapay-server --no-pager
curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:8093/update/latest   # باید ۴۰۰ بدهد
```

سرویس عمداً با **یک worker** اجرا می‌شود. سقف درخواست‌ها و حافظهٔ موقت داخل حافظهٔ همان پروسه است و با چند worker، سقف‌ها چند برابر می‌شوند.

## ۶. Apache و HTTPS

```bash
sudo a2enmod proxy proxy_http headers
# اول در فایل نمونه همهٔ <DOMAIN>ها را با دامنهٔ واقعی عوض کنید
sudo cp virapay.conf.example /etc/apache2/sites-available/<DOMAIN>.conf
sudo a2ensite <DOMAIN>
sudo apache2ctl configtest      # فقط اگر «Syntax OK» بود ادامه دهید
sudo systemctl reload apache2   # هرگز restart نکنید
sudo certbot --apache -d <DOMAIN>
sudo apache2ctl configtest && sudo systemctl reload apache2
```

certbot را فقط با همین دو گزینه اجرا کنید تا به سایت‌های دیگر دست نخورد.

## ۷. ساخت لایسنس

```bash
sudo bash -c 'set -a; . /etc/virapay-server.env; curl -s -X POST http://127.0.0.1:8093/admin/create \
  -H "X-Admin-Token: $ADMIN_TOKEN" -H "Content-Type: application/json" \
  -d "{\"count\": 1, \"note\": \"گوشی اصلی\"}"'
```

کدهای لایسنس فقط یک‌بار نمایش داده می‌شوند. هر کد روی اولین گوشی‌ای که فعالش کند قفل می‌شود. برای جابه‌جایی گوشی از `/admin/reset` و برای لغو از `/admin/revoke` استفاده کنید.

## ۸. ساخت برنامه با کلید عمومی واقعی

```bash
./gradlew assembleRelease -PVIRAPAY_LICENSE_PUBLIC_KEY=<کلید عمومی مرحلهٔ ۲>
```

آدرس سرور در برنامه فعلاً `https://UPDATE-HOST.invalid` است. این فقط جای‌نگهدار است و برنامه با آن هیچ درخواستی نمی‌فرستد. بعد از انتخاب دامنه، آن را با `-PVIRAPAY_LICENSE_SERVER_URL=https://<DOMAIN>` بدهید یا در `gradle.properties` عوض کنید.

## ۹. صندوق پیام (نسخهٔ ۲.۵.۰-بتا۲۱ به بعد)

پیام کاربر و ویراپی پرو، و فایل پیوست، روی همین سرور ذخیره می‌شود. دیگر از ntfy برای گفتگو استفاده نمی‌شود. بدون این به‌روزرسانی، ارسال پیام در برنامه شکست می‌خورد.

پیام عادی و پاسخ مدیر حداکثر ۵ مگابایت پیوست دارند. پیام همگانی حداکثر ۵۰ مگابایت. فایل روی دیسک کنار پایگاه‌داده نوشته می‌شود و داخل SQLite یا حافظهٔ پروسه نمی‌ماند، برای همین سقف حافظهٔ ۲۵۶ مگابایت سرویس عوض نشده است. مهلت gunicorn و Apache از ۱۲۰ ثانیه به ۶۰۰ ثانیه رسیده تا آپلود کند روی لینک ضعیف قطع نشود. ۵۰ مگابایت در ۶۰۰ ثانیه حدود ۰٫۷ مگابیت بر ثانیه لازم دارد. PHP در این مسیر نیست و `upload_max_filesize` اثری ندارد. اگر روزی nginx جلوی Apache باشد، `client_max_body_size 55m` و `proxy_read_timeout 600s` لازم است.

روی سرور، بعد از گرفتن `server.py` تازه:

```bash
sudo cp server.py /opt/virapay-server/server.py
sudo cp virapay-server.service /etc/systemd/system/virapay-server.service
sudo systemctl daemon-reload
sudo systemctl restart virapay-server
```

در فایل سایت Apache مقدار `ProxyTimeout` را ۶۰۰ و `LimitRequestBody` را ۵۴۵۲۵۹۵۲ بگذارید (همان قالب `virapay.conf.example`). سپس فقط reload کنید، restart نکنید:

```bash
sudo apache2ctl configtest && sudo systemctl reload apache2
```

پوشهٔ فایل‌ها خودش کنار پایگاه‌داده ساخته می‌شود، با نام `licenses-support-files` اگر نام پایگاه `licenses.db` باشد. مالک آن باید کاربر `virapay` باشد. این پوشه را در لاگ ننویسید و نسخهٔ پشتیبانش را کنار نسخهٔ پایگاه نگه دارید. فایل‌ها پاک نمی‌شوند؛ تاریخچهٔ گفتگو باید بماند، پس جای دیسک را نگاه کنید.

درخواست‌های دیگر (فعال‌سازی و لایسنس) همچنان بدنهٔ بزرگ را رد می‌کنند. فقط مسیر پیام همگانی تا حدود ۵۲ مگابایت قبول می‌شود.

## بررسی نهایی

- `curl -I https://<DOMAIN>/update/latest` باید کد ۴۰۰ بدهد، چون شناسهٔ دستگاه نفرستاده‌ایم.
- در برنامه، از «درباره» ← «بررسی به‌روزرسانی» را بزنید. بدون لایسنس باید پیام «لایسنس فعالی روی این گوشی نیست» نمایش داده شود.

</div>
