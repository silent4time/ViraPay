<?php
/**
 * Markup for the payment page and the settings screen.
 */
if (!defined('ABSPATH')) {
    exit;
}

function viracard_state_label($state) {
    $map = array(
        'awaiting' => 'در انتظار واریز',
        'review' => 'در انتظار بررسی',
        'paid' => 'پرداخت شد',
        'rejected' => 'رد شد',
        'expired' => 'مهلت تمام شد',
    );
    return isset($map[$state]) ? $map[$state] : 'نامشخص';
}

function viracard_payment_document(array $ctx) {
    $clock = viracard_clock(max(0, (int) $ctx['expires_at'] - (int) $ctx['now']));
    $state = (string) $ctx['state'];
    ob_start();
    ?>
<!DOCTYPE html>
<html lang="fa" dir="rtl">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="referrer" content="no-referrer">
<title><?php echo viracard_h($ctx['title']); ?></title>
<link rel="stylesheet" href="<?php echo viracard_u($ctx['css_fonts']); ?>">
<link rel="stylesheet" href="<?php echo viracard_u($ctx['css_ui']); ?>">
<link rel="stylesheet" href="<?php echo viracard_u($ctx['css_pay']); ?>">
</head>
<body class="vc-pay">
<main class="vc-layout" data-vc-pay data-expires="<?php echo viracard_h((string) $ctx['expires_at']); ?>" data-now="<?php echo viracard_h((string) $ctx['now']); ?>" data-status="<?php echo viracard_u($ctx['status_url']); ?>" data-state="<?php echo viracard_h($state); ?>">
    <section class="vc-stage">
        <p class="vc-kicker">ویراکارت</p>
        <h1>پرداخت سفارش <span dir="ltr"><?php echo viracard_h($ctx['order_no']); ?></span></h1>
        <?php if (!empty($ctx['flash'])) : ?>
            <p class="vc-alert <?php echo $ctx['flash_type'] === 'ok' ? 'vc-alert-ok' : 'vc-alert-error'; ?>"><?php echo viracard_h($ctx['flash']); ?></p>
        <?php endif; ?>
        <?php if ($state === 'paid') : ?>
            <div class="vc-result">
                <strong>پرداخت تأیید شد</strong>
                <p>واریز این سفارش ثبت شد. می‌توانید به صفحهٔ سفارش برگردید.</p>
                <a class="vc-btn vc-btn-primary vc-btn-block" href="<?php echo viracard_u($ctx['received_url']); ?>">مشاهدهٔ سفارش</a>
            </div>
        <?php elseif ($state === 'expired' || $state === 'rejected') : ?>
            <div class="vc-result">
                <strong><?php echo viracard_h(viracard_state_label($state)); ?></strong>
                <p><?php echo $state === 'expired' ? 'مهلت این پرداخت تمام شده است. اگر واریز کرده‌اید با فروشگاه تماس بگیرید.' : 'این پرداخت تأیید نشد.'; ?></p>
            </div>
        <?php else : ?>
            <div class="vc-amount">
                <span class="vc-amount-label">مبلغ قابل پرداخت</span>
                <div class="vc-amount-row">
                    <strong class="vc-amount-num"><?php echo viracard_h($ctx['amount']); ?></strong>
                    <span class="vc-amount-unit"><?php echo viracard_h($ctx['unit_label']); ?></span>
                </div>
                <p class="vc-amount-sub"><?php echo viracard_h($ctx['amount_secondary']); ?></p>
                <p class="vc-hint"><?php echo viracard_h($ctx['amount_hint']); ?></p>
                <div class="vc-actions">
                    <button type="button" class="vc-btn vc-btn-primary" data-copy="<?php echo viracard_h($ctx['amount_copy']); ?>">کپی مبلغ</button>
                </div>
            </div>
            <div class="vc-timer">
                <div>
                    <span>مهلت پرداخت</span>
                    <strong data-clock><?php echo viracard_h($clock); ?></strong>
                </div>
                <i class="vc-bar" data-bar></i>
            </div>
            <p class="vc-status" data-state-label>وضعیت: <?php echo viracard_h(viracard_state_label($state)); ?></p>
            <?php if (!empty($ctx['choose'])) : ?>
                <form class="vc-choose" method="post" action="<?php echo viracard_u($ctx['pick_action']); ?>">
                    <input type="hidden" name="action" value="viracard_pick_card">
                    <input type="hidden" name="order_id" value="<?php echo viracard_h((string) $ctx['order_id']); ?>">
                    <input type="hidden" name="order_key" value="<?php echo viracard_h($ctx['order_key']); ?>">
                    <input type="hidden" name="form_token" value="<?php echo viracard_h($ctx['form_token']); ?>">
                    <p class="vc-help">یکی از کارت‌ها را انتخاب کنید.</p>
                    <div class="vc-choose-grid">
                        <?php foreach ($ctx['choose'] as $card) : ?>
                            <button type="submit" class="vc-pick" name="card_id" value="<?php echo viracard_h($card['id']); ?>" style="--c1:<?php echo viracard_h($card['c1']); ?>;--c2:<?php echo viracard_h($card['c2']); ?>">
                                <span><?php echo viracard_h($card['bank']); ?></span>
                                <b dir="ltr"><?php echo viracard_h($card['mask']); ?></b>
                                <small><?php echo viracard_h($card['holder']); ?></small>
                            </button>
                        <?php endforeach; ?>
                    </div>
                </form>
            <?php elseif (!empty($ctx['card_copy'])) : ?>
                <article class="vc-bank" style="--c1:<?php echo viracard_h($ctx['bank_c1']); ?>;--c2:<?php echo viracard_h($ctx['bank_c2']); ?>">
                    <header>
                        <strong><?php echo viracard_h($ctx['bank_name']); ?></strong>
                        <span>کارت‌به‌کارت</span>
                    </header>
                    <i class="vc-chip" aria-hidden="true"></i>
                    <p class="vc-pan" dir="ltr"><?php echo viracard_h($ctx['card_spaced']); ?></p>
                    <footer>
                        <span><?php echo viracard_h($ctx['holder']); ?></span>
                        <b dir="ltr"><?php echo viracard_h($ctx['card_last4']); ?></b>
                    </footer>
                </article>
                <div class="vc-actions">
                    <button type="button" class="vc-btn vc-btn-primary" data-copy="<?php echo viracard_h($ctx['card_copy']); ?>">کپی شماره کارت</button>
                    <?php if (!empty($ctx['sheba_copy'])) : ?>
                        <button type="button" class="vc-btn vc-btn-ghost" data-copy="<?php echo viracard_h($ctx['sheba_copy']); ?>">کپی شبا</button>
                    <?php endif; ?>
                </div>
                <?php if (!empty($ctx['sheba_spaced'])) : ?>
                    <p class="vc-sheba" dir="ltr"><?php echo viracard_h($ctx['sheba_spaced']); ?></p>
                <?php endif; ?>
            <?php endif; ?>
            <?php if ($ctx['receipt_mode'] !== 'off' || $ctx['tracking_mode'] !== 'off') : ?>
                <form class="vc-form" method="post" enctype="multipart/form-data" action="<?php echo viracard_u($ctx['proof_action']); ?>">
                    <input type="hidden" name="action" value="viracard_proof">
                    <input type="hidden" name="order_id" value="<?php echo viracard_h((string) $ctx['order_id']); ?>">
                    <input type="hidden" name="order_key" value="<?php echo viracard_h($ctx['order_key']); ?>">
                    <input type="hidden" name="form_token" value="<?php echo viracard_h($ctx['form_token']); ?>">
                    <?php if ($ctx['tracking_mode'] !== 'off') : ?>
                        <label class="vc-field">شماره رهگیری <?php echo $ctx['tracking_mode'] === 'required' ? '(الزامی)' : '(اختیاری)'; ?>
                            <input name="tracking" inputmode="text" dir="ltr" maxlength="40" value="<?php echo viracard_h($ctx['tracking_value']); ?>" <?php echo $ctx['tracking_mode'] === 'required' ? 'required' : ''; ?>>
                        </label>
                    <?php endif; ?>
                    <?php if ($ctx['receipt_mode'] !== 'off') : ?>
                        <label class="vc-file">تصویر رسید <?php echo $ctx['receipt_mode'] === 'required' ? '(الزامی)' : '(اختیاری)'; ?>
                            <input class="vc-file-input" data-file type="file" name="receipt" accept="image/jpeg,image/png,image/webp,image/gif" <?php echo $ctx['receipt_mode'] === 'required' && empty($ctx['has_receipt']) ? 'required' : ''; ?>>
                            <span class="vc-btn vc-btn-ghost">انتخاب تصویر رسید</span>
                            <span class="vc-file-name" data-file-name>فایلی انتخاب نشده</span>
                        </label>
                        <?php if (!empty($ctx['has_receipt'])) : ?><p class="vc-help">یک رسید قبلاً ثبت شده است. بارگذاری دوباره آن را عوض می‌کند.</p><?php endif; ?>
                    <?php endif; ?>
                    <button class="vc-btn vc-btn-primary vc-btn-block" type="submit">ثبت اطلاعات پرداخت</button>
                </form>
            <?php else : ?>
                <p class="vc-help">پس از واریز <?php echo !empty($ctx['unique_applied']) ? 'دقیق ' : ''; ?>مبلغ، تأیید روی همین صفحه دیده می‌شود. این صفحه را نبندید.</p>
            <?php endif; ?>
        <?php endif; ?>
    </section>
    <aside class="vc-side">
        <h2>راهنمای واریز</h2>
        <ol class="vc-steps">
            <?php if (!empty($ctx['unique_applied'])) : ?>
            <li>مبلغ را دقیق کپی کنید. رند کردن، سفارش را از واریز جدا می‌کند.</li>
            <?php else : ?>
            <li>مبلغ را از همین صفحه کپی کنید و به همان کارت واریز کنید.</li>
            <?php endif; ?>
            <li>شماره کارت را کپی کنید و کارت‌به‌کارت را در همراه بانک انجام دهید.</li>
            <li>اگر شماره رهگیری یا تصویر رسید خواسته شده، همین‌جا ثبت کنید.</li>
            <li>صفحه را باز نگه دارید تا وضعیت به «پرداخت شد» عوض شود.</li>
        </ol>
        <p class="vc-note"><?php echo viracard_h($ctx['instructions']); ?></p>
    </aside>
</main>
<script src="<?php echo viracard_u($ctx['js_pay']); ?>"></script>
</body>
</html>
    <?php
    return ob_get_clean();
}

function viracard_admin_markup(array $ctx) {
    $s = $ctx['settings'];
    ob_start();
    ?>
<div class="viracard-admin" dir="rtl" lang="fa">
    <?php if (!empty($ctx['notice'])) : ?>
        <p class="vc-alert <?php echo $ctx['notice_type'] === 'ok' ? 'vc-alert-ok' : 'vc-alert-error'; ?>"><?php echo viracard_h($ctx['notice']); ?></p>
    <?php endif; ?>
    <form method="post" action="<?php echo viracard_u($ctx['form_action']); ?>">
        <input type="hidden" name="page" value="viracard">
        <input type="hidden" name="_wpnonce" value="<?php echo viracard_h($ctx['nonce']); ?>">
        <header class="vc-hero">
            <div class="vc-hero-copy">
                <span class="vc-mark">و</span>
                <div>
                    <p class="vc-kicker">ووکامرس</p>
                    <h1>ویراکارت</h1>
                    <p>کارت‌به‌کارت با تأیید خودکار ویراپِی</p>
                </div>
            </div>
            <div class="vc-actions">
                <button class="vc-btn vc-btn-primary" type="submit" name="do_save" value="1">ذخیره تنظیمات</button>
                <button class="vc-btn vc-btn-dark" type="submit" name="do_test" value="1">آزمایش اتصال</button>
            </div>
        </header>

        <section class="vc-section">
            <div class="vc-section-head">
                <h2>کارت‌های مقصد</h2>
                <button class="vc-btn vc-btn-ghost" type="button" data-add-card>افزودن کارت</button>
            </div>
            <p class="vc-help">شماره کارت ۱۶ رقمی است. شبا اختیاری است. هر کارت را می‌توان جدا خاموش کرد.</p>
            <div class="vc-segment" role="radiogroup" aria-label="روش انتخاب کارت">
                <?php
                $strategies = array(
                    'rotate' => 'چرخشی',
                    'random' => 'تصادفی',
                    'fixed' => 'کارت ثابت',
                    'choose' => 'انتخاب مشتری',
                );
                foreach ($strategies as $value => $label) :
                    ?>
                    <label><input type="radio" name="card_strategy" value="<?php echo viracard_h($value); ?>" <?php checked_radio($s['card_strategy'], $value); ?>> <?php echo viracard_h($label); ?></label>
                <?php endforeach; ?>
            </div>
            <label class="vc-field vc-field-narrow">کارت ثابت
                <select name="fixed_card">
                    <option value="">اولین کارت فعال</option>
                    <?php foreach ($s['cards'] as $card) : ?>
                        <option value="<?php echo viracard_h($card['id']); ?>" <?php echo $s['fixed_card'] === $card['id'] ? 'selected' : ''; ?>><?php echo viracard_h(viracard_mask_card($card['number']) . ' ' . $card['holder']); ?></option>
                    <?php endforeach; ?>
                </select>
            </label>
            <div class="vc-cards" data-card-list>
                <?php foreach ($s['cards'] as $index => $card) {
                    echo viracard_card_fields($index, $card, $ctx['banks']);
                } ?>
            </div>
            <template id="vc-card-template"><?php echo viracard_card_fields('__i__', array(
                'id' => '',
                'number' => '',
                'holder' => '',
                'bank' => 'mellat',
                'iban' => '',
                'enabled' => 'yes',
            ), $ctx['banks']); ?></template>
        </section>

        <section class="vc-section">
            <h2>اتصال ویراپِی</h2>
            <p class="vc-help">در ویراپِی یک فروشگاه از نوع ویترین بسازید. نشانی زیر و همین توکن را آنجا بگذارید. برنامه واریز را با امضا به این نشانی می‌فرستد.</p>
            <label class="vc-field">نشانی وب‌هوک
                <input class="vc-url" dir="ltr" readonly value="<?php echo viracard_h($ctx['webhook_url']); ?>" data-copy-source="webhook">
            </label>
            <div class="vc-actions">
                <button class="vc-btn vc-btn-ghost" type="button" data-copy-target="webhook">کپی نشانی</button>
                <a class="vc-btn vc-btn-ghost" href="<?php echo viracard_u($ctx['check_url']); ?>">بررسی به‌روزرسانی</a>
            </div>
            <div class="vc-grid">
                <label class="vc-field">توکن مشترک
                    <input name="api_token" type="password" dir="ltr" autocomplete="off" value="<?php echo viracard_h($s['api_token']); ?>" placeholder="توکن را بنویسید یا بسازید">
                </label>
                <div class="vc-field">آخرین پینگ گوشی
                    <p class="vc-pill <?php echo !empty($ctx['ping_fresh']) ? 'is-on' : ''; ?>"><?php echo viracard_h($ctx['ping_label']); ?></p>
                </div>
            </div>
            <div class="vc-actions">
                <button class="vc-btn vc-btn-ghost" type="button" data-make-token="api_token">ساخت توکن</button>
            </div>
            <p class="vc-help">نرم‌افزار، روی هر دستگاهی، با توکن زیر از همین سایت سفارش می‌سازد. ویراپِی همان فروشگاه را تأیید می‌کند. این توکن را در ویراپِی نگذارید.</p>
            <label class="vc-field">توکن نرم‌افزار
                <input name="software_token" type="password" dir="ltr" autocomplete="off" value="<?php echo viracard_h(isset($s['software_token']) ? $s['software_token'] : ''); ?>" placeholder="توکن نرم‌افزار را بنویسید یا بسازید">
            </label>
            <div class="vc-actions">
                <button class="vc-btn vc-btn-ghost" type="button" data-make-token="software_token">ساخت توکن نرم‌افزار</button>
            </div>
        </section>

        <section class="vc-section">
            <h2>تطبیق و مهلت</h2>
            <div class="vc-grid">
                <label class="vc-switch"><input type="checkbox" name="enabled" value="1" <?php echo $s['enabled'] === 'yes' ? 'checked' : ''; ?>> <span>درگاه در تسویه‌حساب فعال باشد</span></label>
                <label class="vc-switch"><input type="checkbox" name="auto_approve" value="1" <?php echo $s['auto_approve'] === 'yes' ? 'checked' : ''; ?>> <span>تأیید خودکار پس از جور شدن واریز</span></label>
                <label class="vc-switch"><input type="checkbox" name="unique_amount" value="1" <?php echo $s['unique_amount'] === 'yes' ? 'checked' : ''; ?>> <span>مبلغ یکتا برای هر سفارش</span></label>
            </div>
            <div class="vc-grid">
                <label class="vc-field">واحد مبلغ فروشگاه
                    <select name="amount_unit">
                        <option value="toman" <?php echo $s['amount_unit'] === 'toman' ? 'selected' : ''; ?>>تومان</option>
                        <option value="rial" <?php echo $s['amount_unit'] === 'rial' ? 'selected' : ''; ?>>ریال</option>
                    </select>
                </label>
                <?php $vc_direction = isset($s['unique_direction']) && $s['unique_direction'] === 'subtract' ? 'subtract' : 'add'; ?>
                <label class="vc-field">روش مبلغ یکتا
                    <select name="unique_direction">
                        <option value="add" <?php echo $vc_direction === 'add' ? 'selected' : ''; ?>>افزایش مبلغ (اضافه کردن عدد یکتا)</option>
                        <option value="subtract" <?php echo $vc_direction === 'subtract' ? 'selected' : ''; ?>>کاهش مبلغ (تخفیف جزئی یکتا، بدون افزایش قیمت)</option>
                    </select>
                </label>
                <label class="vc-field">کمترین دنباله
                    <input name="unique_min" inputmode="numeric" value="<?php echo viracard_h((string) $s['unique_min']); ?>">
                </label>
                <label class="vc-field">بیشترین دنباله
                    <input name="unique_max" inputmode="numeric" value="<?php echo viracard_h((string) $s['unique_max']); ?>">
                </label>
                <label class="vc-field">پنجرهٔ تطبیق (دقیقه)
                    <input name="time_window" inputmode="numeric" value="<?php echo viracard_h((string) $s['time_window']); ?>">
                </label>
                <label class="vc-field">مهلت سفارش (دقیقه)
                    <input name="order_timeout" inputmode="numeric" value="<?php echo viracard_h((string) $s['order_timeout']); ?>">
                </label>
            </div>
            <p class="vc-help">دنباله به واحد فروشگاه است و بسته به «روش مبلغ یکتا» به مبلغ اضافه یا از آن کم می‌شود تا دو سفارش هم‌قیمت قاطی نشوند. در حالت کاهش، مشتری کمی کمتر از قیمت محصول می‌پردازد و قیمت هرگز بیشتر نمی‌شود. ویراپِی مبلغ پیامک را ریال می‌فرستد. پنجرهٔ تطبیق را از ۳۰ دقیقه بیشتر نگذارید، چون گوشی پیامک کهنه‌تر را نمی‌فرستد.</p>
        </section>

        <section class="vc-section">
            <h2>اطلاعات مشتری</h2>
            <div class="vc-grid">
                <fieldset>
                    <legend>تصویر رسید</legend>
                    <?php echo viracard_mode_radios('receipt_mode', $s['receipt_mode']); ?>
                </fieldset>
                <fieldset>
                    <legend>شماره رهگیری</legend>
                    <?php echo viracard_mode_radios('tracking_mode', $s['tracking_mode']); ?>
                </fieldset>
            </div>
            <div class="vc-grid">
                <label class="vc-field">عنوان در تسویه‌حساب
                    <input name="title" value="<?php echo viracard_h($s['title']); ?>">
                </label>
                <label class="vc-field">توضیح کوتاه
                    <input name="description" value="<?php echo viracard_h($s['description']); ?>">
                </label>
            </div>
            <label class="vc-field">راهنمای صفحهٔ پرداخت
                <textarea name="instructions" rows="3"><?php echo viracard_h($s['instructions']); ?></textarea>
            </label>
        </section>

        <section class="vc-section">
            <h2>اعلان و به‌روزرسانی</h2>
            <div class="vc-grid">
                <label class="vc-switch"><input type="checkbox" name="notify_customer" value="1" <?php echo $s['notify_customer'] === 'yes' ? 'checked' : ''; ?>> <span>ایمیل به مشتری</span></label>
                <label class="vc-switch"><input type="checkbox" name="notify_admin" value="1" <?php echo $s['notify_admin'] === 'yes' ? 'checked' : ''; ?>> <span>ایمیل به مدیر</span></label>
            </div>
            <label class="vc-field">کلید به‌روزرسانی کاریونیت
                <input name="update_key" type="password" dir="ltr" autocomplete="off" value="" placeholder="<?php echo $s['update_key'] !== '' ? 'کلید ذخیره شده است' : 'cuk_…'; ?>">
            </label>
            <label class="vc-switch"><input type="checkbox" name="clear_update_key" value="1"> <span>پاک کردن کلید به‌روزرسانی</span></label>
            <p class="vc-help">اگر در wp-config مقدار CARUNIT_UPDATE_KEY باشد، همان مقدم است. شناسهٔ محصول روی سرور به‌روزرسانی viracard است.</p>
            <div class="vc-actions">
                <button class="vc-btn vc-btn-primary" type="submit" name="do_save" value="1">ذخیره تنظیمات</button>
            </div>
        </section>
    </form>

    <section class="vc-section">
        <h2>رویدادهای ویراپِی</h2>
        <div class="vc-table-wrap">
            <table class="vc-table">
                <thead><tr><th>زمان</th><th>رویداد</th><th>نتیجه</th><th>سفارش</th><th>شرح</th></tr></thead>
                <tbody>
                <?php if (!$ctx['events']) : ?>
                    <tr><td colspan="5">هنوز رویدادی ثبت نشده است.</td></tr>
                <?php else : foreach ($ctx['events'] as $event) : ?>
                    <tr>
                        <td dir="ltr"><?php echo viracard_h($event['time']); ?></td>
                        <td><?php echo viracard_h($event['event']); ?></td>
                        <td><?php echo viracard_h($event['result']); ?></td>
                        <td dir="ltr"><?php echo $event['order_id'] ? viracard_h((string) $event['order_id']) : '—'; ?></td>
                        <td><?php echo viracard_h($event['detail']); ?></td>
                    </tr>
                <?php endforeach; endif; ?>
                </tbody>
            </table>
        </div>
    </section>
</div>
    <?php
    return ob_get_clean();
}

function viracard_mode_radios($name, $current) {
    $options = array(
        'off' => 'خاموش',
        'optional' => 'اختیاری',
        'required' => 'الزامی',
    );
    $html = '<div class="vc-segment">';
    foreach ($options as $value => $label) {
        $html .= '<label><input type="radio" name="' . viracard_h($name) . '" value="' . viracard_h($value) . '" ' . ($current === $value ? 'checked' : '') . '> ' . viracard_h($label) . '</label>';
    }
    return $html . '</div>';
}

function viracard_card_fields($index, array $card, array $banks) {
    $id = isset($card['id']) ? $card['id'] : '';
    $enabled = !isset($card['enabled']) || $card['enabled'] === 'yes';
    ob_start();
    ?>
    <article class="vc-card">
        <input type="hidden" name="cards[<?php echo viracard_h((string) $index); ?>][id]" value="<?php echo viracard_h($id); ?>">
        <div class="vc-grid">
            <label class="vc-field">شماره کارت
                <input name="cards[<?php echo viracard_h((string) $index); ?>][number]" dir="ltr" inputmode="numeric" value="<?php echo viracard_h(isset($card['number']) ? $card['number'] : ''); ?>">
            </label>
            <label class="vc-field">نام دارنده
                <input name="cards[<?php echo viracard_h((string) $index); ?>][holder]" value="<?php echo viracard_h(isset($card['holder']) ? $card['holder'] : ''); ?>">
            </label>
            <label class="vc-field">بانک
                <select name="cards[<?php echo viracard_h((string) $index); ?>][bank]">
                    <?php foreach ($banks as $bank_id => $bank) : ?>
                        <option value="<?php echo viracard_h($bank_id); ?>" <?php echo (isset($card['bank']) ? $card['bank'] : '') === $bank_id ? 'selected' : ''; ?>><?php echo viracard_h($bank['name']); ?></option>
                    <?php endforeach; ?>
                </select>
            </label>
            <label class="vc-field">شبا (اختیاری)
                <input name="cards[<?php echo viracard_h((string) $index); ?>][iban]" dir="ltr" value="<?php echo viracard_h(isset($card['iban']) ? $card['iban'] : ''); ?>">
            </label>
        </div>
        <div class="vc-actions">
            <label class="vc-switch"><input type="checkbox" name="cards[<?php echo viracard_h((string) $index); ?>][enabled]" value="1" <?php echo $enabled ? 'checked' : ''; ?>> <span>فعال</span></label>
            <button class="vc-btn vc-btn-danger" type="button" data-remove-card>حذف</button>
        </div>
    </article>
    <?php
    return ob_get_clean();
}

function viracard_order_panel(array $ctx) {
    ob_start();
    ?>
    <div class="viracard-admin vc-order" dir="rtl" lang="fa">
        <p class="vc-kicker">ویراکارت</p>
        <p class="vc-pill"><?php echo viracard_h($ctx['state_label']); ?></p>
        <dl class="vc-dl">
            <div><dt>مبلغ مورد انتظار</dt><dd><?php echo viracard_h($ctx['amount']); ?></dd></div>
            <div><dt>کارت</dt><dd dir="ltr"><?php echo viracard_h($ctx['card']); ?></dd></div>
            <div><dt>رهگیری مشتری</dt><dd dir="ltr"><?php echo viracard_h($ctx['tracking'] !== '' ? $ctx['tracking'] : '—'); ?></dd></div>
            <div><dt>رهگیری پیامک</dt><dd dir="ltr"><?php echo viracard_h($ctx['sms_tracking'] !== '' ? $ctx['sms_tracking'] : '—'); ?></dd></div>
            <div><dt>مهلت</dt><dd dir="ltr"><?php echo viracard_h($ctx['expires']); ?></dd></div>
        </dl>
        <?php if (!empty($ctx['receipt_url'])) : ?>
            <p><a class="vc-btn vc-btn-ghost" href="<?php echo viracard_u($ctx['receipt_url']); ?>" target="_blank" rel="noopener">مشاهدهٔ رسید</a></p>
            <img class="vc-receipt" alt="رسید واریز" src="<?php echo viracard_u($ctx['receipt_url']); ?>">
        <?php endif; ?>
        <?php if (!empty($ctx['can_decide'])) : ?>
            <form method="post" action="<?php echo viracard_u($ctx['decide_action']); ?>" class="vc-actions">
                <input type="hidden" name="action" value="viracard_decide">
                <input type="hidden" name="order_id" value="<?php echo viracard_h((string) $ctx['order_id']); ?>">
                <input type="hidden" name="_wpnonce" value="<?php echo viracard_h($ctx['nonce']); ?>">
                <button class="vc-btn vc-btn-primary" type="submit" name="decision" value="approve">تأیید پرداخت</button>
                <button class="vc-btn vc-btn-danger" type="submit" name="decision" value="reject">رد پرداخت</button>
            </form>
        <?php endif; ?>
    </div>
    <?php
    return ob_get_clean();
}

function checked_radio($current, $value) {
    echo $current === $value ? 'checked' : '';
}
