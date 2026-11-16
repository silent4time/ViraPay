<?php
/**
 * Pure helpers: digits, money, card checks, and the ViraPay HMAC.
 * No WordPress calls, so the same file runs under PHPUnit-style tests.
 */
if (!defined('ABSPATH')) {
    exit;
}

function viracard_h($value) {
    $text = (string) $value;
    if (function_exists('esc_html')) {
        return esc_html($text);
    }
    return htmlspecialchars($text, ENT_QUOTES, 'UTF-8');
}

function viracard_u($value) {
    $text = (string) $value;
    if (function_exists('esc_url')) {
        return esc_url($text);
    }
    return htmlspecialchars($text, ENT_QUOTES, 'UTF-8');
}

function viracard_fa_to_en($value) {
    return strtr((string) $value, array(
        '۰' => '0', '۱' => '1', '۲' => '2', '۳' => '3', '۴' => '4',
        '۵' => '5', '۶' => '6', '۷' => '7', '۸' => '8', '۹' => '9',
        '٠' => '0', '١' => '1', '٢' => '2', '٣' => '3', '٤' => '4',
        '٥' => '5', '٦' => '6', '٧' => '7', '٨' => '8', '٩' => '9',
    ));
}

function viracard_fa_digits($value) {
    return strtr((string) $value, array(
        '0' => '۰', '1' => '۱', '2' => '۲', '3' => '۳', '4' => '۴',
        '5' => '۵', '6' => '۶', '7' => '۷', '8' => '۸', '9' => '۹',
        ',' => '٬',
    ));
}

function viracard_digits($value) {
    $text = viracard_fa_to_en($value);
    return preg_replace('/\D+/', '', $text);
}

function viracard_ref($value) {
    $text = strtoupper(viracard_fa_to_en((string) $value));
    $text = preg_replace('/[^A-Z0-9]/', '', $text);
    return substr($text, 0, 40);
}

function viracard_sign($token, $timestamp, $event_id, $raw) {
    return 'sha256=' . hash_hmac('sha256', $timestamp . '.' . $event_id . '.' . $raw, (string) $token);
}

/**
 * @param array $seen_ids map of event id => true
 * @return array{ok:bool,error:string}
 */
function viracard_verify_webhook($token, $authorization, $timestamp, $event_id, $signature, $raw, $now, array $seen_ids) {
    $token = trim((string) $token);
    if (strlen($token) < 16) {
        return array('ok' => false, 'error' => 'notoken');
    }
    $sent = trim((string) $authorization);
    if (stripos($sent, 'Bearer ') === 0) {
        $sent = trim(substr($sent, 7));
    }
    if ($sent === '' || !hash_equals($token, $sent)) {
        return array('ok' => false, 'error' => 'bearer');
    }
    $timestamp = trim((string) $timestamp);
    $event_id = trim((string) $event_id);
    $signature = strtolower(trim((string) $signature));
    if (!preg_match('/^\d{10}$/', $timestamp)) {
        return array('ok' => false, 'error' => 'time');
    }
    if (!preg_match('/^[A-Za-z0-9]{16,64}$/', $event_id)) {
        return array('ok' => false, 'error' => 'id');
    }
    if (abs((int) $now - (int) $timestamp) > 300) {
        return array('ok' => false, 'error' => 'skew');
    }
    if (isset($seen_ids[$event_id])) {
        return array('ok' => false, 'error' => 'replay');
    }
    $expect = viracard_sign($token, $timestamp, $event_id, (string) $raw);
    if (strlen($signature) !== strlen($expect) || !hash_equals($expect, $signature)) {
        return array('ok' => false, 'error' => 'signature');
    }
    return array('ok' => true, 'error' => '');
}

function viracard_luhn($number) {
    $number = viracard_digits($number);
    if (!preg_match('/^\d{16}$/', $number)) {
        return false;
    }
    $sum = 0;
    $alt = false;
    for ($i = strlen($number) - 1; $i >= 0; $i--) {
        $n = (int) $number[$i];
        if ($alt) {
            $n *= 2;
            if ($n > 9) {
                $n -= 9;
            }
        }
        $sum += $n;
        $alt = !$alt;
    }
    return $sum % 10 === 0;
}

function viracard_valid_sheba($value) {
    $text = strtoupper(preg_replace('/\s+/', '', viracard_fa_to_en((string) $value)));
    if ($text === '') {
        return true;
    }
    if (!preg_match('/^IR\d{24}$/', $text)) {
        return false;
    }
    $rearranged = substr($text, 4) . '1827' . substr($text, 2, 2);
    $mod = 0;
    $len = strlen($rearranged);
    for ($i = 0; $i < $len; $i++) {
        $mod = ($mod * 10 + (int) $rearranged[$i]) % 97;
    }
    return $mod === 1;
}

function viracard_format_card($number) {
    $digits = viracard_digits($number);
    return trim(chunk_split($digits, 4, ' '));
}

function viracard_format_sheba($value) {
    $text = strtoupper(preg_replace('/\s+/', '', viracard_fa_to_en((string) $value)));
    return trim(chunk_split($text, 4, ' '));
}

function viracard_mask_card($number) {
    $digits = viracard_digits($number);
    if (strlen($digits) < 4) {
        return '';
    }
    return '•••• •••• •••• ' . substr($digits, -4);
}

function viracard_major_to_rial($major, $unit) {
    $value = (float) $major;
    if (!is_finite($value) || $value <= 0) {
        return 0;
    }
    if ($unit === 'rial') {
        return (int) round($value);
    }
    return (int) round($value * 10);
}

function viracard_money_parts($rial, $unit) {
    $rial = (int) $rial;
    if ($unit === 'rial') {
        return array(
            'primary' => viracard_fa_digits(number_format($rial)),
            'unit' => 'ریال',
            'copy' => (string) $rial,
            'secondary' => viracard_fa_digits(number_format(intdiv($rial, 10))) . ' تومان',
            'hint' => 'در همراه بانک واحد را روی ریال بگذارید و همین عدد را وارد کنید.',
        );
    }
    $toman = intdiv($rial, 10);
    return array(
        'primary' => viracard_fa_digits(number_format($toman)),
        'unit' => 'تومان',
        'copy' => (string) $toman,
        'secondary' => viracard_fa_digits(number_format($rial)) . ' ریال',
        'hint' => 'در همراه بانک واحد را روی تومان بگذارید و همین عدد را وارد کنید.',
    );
}

function viracard_clock($seconds) {
    $seconds = max(0, (int) $seconds);
    $m = intdiv($seconds, 60);
    $s = $seconds % 60;
    return viracard_fa_digits(sprintf('%02d:%02d', $m, $s));
}
