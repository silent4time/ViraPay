<?php
/**
 * Render the real payment and settings markup for screenshots.
 * Run: php tests/preview.php /tmp/viracard-preview
 */
define('ABSPATH', __DIR__);
require dirname(__DIR__) . '/includes/viracard-protocol.php';
require dirname(__DIR__) . '/includes/viracard-banks.php';
require dirname(__DIR__) . '/includes/viracard-views.php';

$out = isset($argv[1]) ? $argv[1] : sys_get_temp_dir() . '/viracard-preview';
if (!is_dir($out)) {
    mkdir($out, 0777, true);
}
$root = realpath(dirname(__DIR__));
$base = 'file://' . $root . '/assets/';

function preview_sheba($bban) {
    for ($i = 0; $i < 100; $i++) {
        $candidate = 'IR' . sprintf('%02d', $i) . $bban;
        if (viracard_valid_sheba($candidate)) {
            return $candidate;
        }
    }
    return '';
}

$now = time();
$sheba = preview_sheba('0170000000123456789012');
$pay = viracard_payment_document(array(
    'title' => 'پرداخت سفارش ۱۰۴۲',
    'css_fonts' => $base . 'css/fonts.css',
    'css_ui' => $base . 'css/ui.css',
    'css_pay' => $base . 'css/pay.css',
    'js_pay' => $base . 'js/pay.js',
    'expires_at' => $now + 29 * 60 + 40,
    'now' => $now,
    'status_url' => '',
    'state' => 'awaiting',
    'order_no' => '1042',
    'flash' => '',
    'flash_type' => '',
    'amount' => viracard_fa_digits(number_format(150237)),
    'unit_label' => 'تومان',
    'amount_secondary' => viracard_fa_digits(number_format(1502370)) . ' ریال',
    'amount_hint' => 'در همراه بانک واحد را روی تومان بگذارید و همین عدد را وارد کنید.',
    'amount_copy' => '150237',
    'unique_applied' => true,
    'choose' => array(),
    'pick_action' => '#',
    'order_id' => 1042,
    'order_key' => 'wc_order_preview',
    'form_token' => 'preview',
    'card_copy' => '6037997512345670',
    'bank_c1' => '#C4161C',
    'bank_c2' => '#6E0C10',
    'bank_name' => 'بانک ملت',
    'card_spaced' => '6037 9975 1234 5670',
    'holder' => 'کار یونیت فروش',
    'card_last4' => '5670',
    'sheba_copy' => $sheba,
    'sheba_spaced' => viracard_format_sheba($sheba),
    'receipt_mode' => 'optional',
    'tracking_mode' => 'required',
    'proof_action' => '#',
    'tracking_value' => '',
    'has_receipt' => false,
    'received_url' => '#',
    'instructions' => 'مبلغ را دقیق و به همین کارت واریز کنید. دنبالهٔ مبلغ این سفارش را از سفارش‌های دیگر جدا می‌کند.',
));
file_put_contents($out . '/pay.html', $pay);

$settings = array(
    'enabled' => 'yes',
    'title' => 'کارت به کارت',
    'description' => 'پرداخت کارت‌به‌کارت. مبلغ دقیق بعد از ثبت سفارش نشان داده می‌شود.',
    'instructions' => 'مبلغ را دقیق و به همان کارت واریز کنید.',
    'amount_unit' => 'toman',
    'card_strategy' => 'rotate',
    'fixed_card' => 'c1a2b3c4d',
    'cards' => array(
        array('id' => 'c1a2b3c4d', 'number' => '6037997512345670', 'holder' => 'کار یونیت فروش', 'bank' => 'mellat', 'iban' => $sheba, 'enabled' => 'yes'),
        array('id' => 'c5e6f7a8b', 'number' => '6219861012345673', 'holder' => 'کار یونیت فروش', 'bank' => 'saman', 'iban' => '', 'enabled' => 'yes'),
    ),
    'api_token' => '',
    'auto_approve' => 'yes',
    'unique_amount' => 'yes',
    'unique_direction' => 'add',
    'unique_min' => 100,
    'unique_max' => 900,
    'time_window' => 30,
    'order_timeout' => 30,
    'receipt_mode' => 'optional',
    'tracking_mode' => 'optional',
    'notify_customer' => 'yes',
    'notify_admin' => 'yes',
    'update_key' => '',
);
$admin = viracard_admin_markup(array(
    'settings' => $settings,
    'banks' => viracard_banks(),
    'form_action' => '#',
    'nonce' => 'preview',
    'notice' => '',
    'notice_type' => '',
    'webhook_url' => 'https://shop.example/wp-json/viracard/v1/hook',
    'check_url' => '#',
    'ping_label' => 'آخرین پینگ فروشگاه در ۱۴۰۵/۰۸/۲۵ ۱۴:۱۰',
    'ping_fresh' => true,
    'events' => array(
        array('time' => '08/25 14:10', 'event' => 'ping', 'result' => 'ok', 'order_id' => 0, 'detail' => 'پینگ ویراپِی'),
        array('time' => '08/25 14:12', 'event' => 'payment', 'result' => 'paid', 'order_id' => 1042, 'detail' => 'سفارش پرداخت‌شده شد.'),
    ),
));
$html = '<!DOCTYPE html><html lang="fa" dir="rtl"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"><title>ویراکارت</title>'
    . '<link rel="stylesheet" href="' . htmlspecialchars($base . 'css/fonts.css', ENT_QUOTES, 'UTF-8') . '">'
    . '<link rel="stylesheet" href="' . htmlspecialchars($base . 'css/ui.css', ENT_QUOTES, 'UTF-8') . '">'
    . '<link rel="stylesheet" href="' . htmlspecialchars($base . 'css/admin.css', ENT_QUOTES, 'UTF-8') . '">'
    . '</head><body style="margin:0;background:#F4F4F4;padding:24px">' . $admin
    . '<script src="' . htmlspecialchars($base . 'js/admin.js', ENT_QUOTES, 'UTF-8') . '"></script></body></html>';
file_put_contents($out . '/admin.html', $html);
echo "wrote $out\n";
