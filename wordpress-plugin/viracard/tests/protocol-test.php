<?php
/**
 * Pure tests. Run: php tests/protocol-test.php
 */
define('ABSPATH', __DIR__);
require dirname(__DIR__) . '/includes/viracard-protocol.php';
require dirname(__DIR__) . '/includes/viracard-match.php';

$failed = 0;
function check($label, $cond) {
    global $failed;
    if ($cond) {
        echo "ok  $label\n";
        return;
    }
    $failed++;
    echo "FAIL $label\n";
}

$token = 'secret-token-value';
$raw = '{"event":"ping"}';
$sig = viracard_sign($token, '1700000000', 'abc123def4567890', $raw);
check('signature matches the shared vector', $sig === 'sha256=b21902ba8c3e26ed8b2fed3f72624ba085cf8f6e5f9a9d83c14bf925a647b669');

$ok = viracard_verify_webhook($token, 'Bearer ' . $token, '1700000000', 'abc123def4567890', $sig, $raw, 1700000000, array());
check('valid webhook', $ok['ok'] === true);
$bad = viracard_verify_webhook($token, 'Bearer other-token-value', '1700000000', 'abc123def4567890', $sig, $raw, 1700000000, array());
check('bearer rejected', $bad['error'] === 'bearer');
$skew = viracard_verify_webhook($token, 'Bearer ' . $token, '1700000000', 'abc123def4567890', $sig, $raw, 1700000401, array());
check('old timestamp rejected', $skew['error'] === 'skew');
$replay = viracard_verify_webhook($token, 'Bearer ' . $token, '1700000000', 'abc123def4567890', $sig, $raw, 1700000000, array('abc123def4567890' => true));
check('replay rejected', $replay['error'] === 'replay');
$tamper = viracard_verify_webhook($token, 'Bearer ' . $token, '1700000000', 'abc123def4567890', $sig, $raw . ' ', 1700000000, array());
check('tampered body rejected', $tamper['error'] === 'signature');

check('luhn sample', viracard_luhn('6037997512345670'));
check('luhn reject', viracard_luhn('6037997512345671') === false);
check('persian digits', viracard_digits('۶۰۳۷۹۹۷۵۱۲۳۴۵۶۷۰') === '6037997512345670');

$base = 1500000;
$alloc = viracard_allocate_amount($base, array($base + 1000), true, 100, 102, 'toman');
check('unique offset skips the used tail', $alloc['ok'] && $alloc['expected'] !== $base + 1000 && $alloc['offset'] % 10 === 0);
$plain = viracard_allocate_amount($base, array($base), false, 100, 900, 'toman');
check('plain amount stays exact', $plain['expected'] === $base && $plain['offset'] === 0);
$stuck = viracard_allocate_amount(10, array(11), true, 1, 1, 'rial');
check('exhausted range fails', $stuck['ok'] === false);


// --- جهت مبلغ یکتا: افزایش (پیش‌فرض) و کاهش (تخفیف جزئی یکتا) ---
$ok_add = true;
for ($i = 0; $i < 200; $i++) {
    $a = viracard_allocate_amount($base, array(), true, 100, 900, 'toman');
    $e = viracard_allocate_amount($base, array(), true, 100, 900, 'toman', 'add');
    foreach (array($a, $e) as $row) {
        if (!$row['ok'] || $row['expected'] < $base + 1000 || $row['expected'] > $base + 9000 || $row['offset'] !== $row['expected'] - $base) {
            $ok_add = false;
        }
    }
}
check('add mode (default and explicit) stays above the base', $ok_add);
$unknown = viracard_allocate_amount($base, array(), true, 100, 900, 'toman', 'whatever');
check('unknown direction behaves like add', $unknown['ok'] && $unknown['expected'] > $base);

$ok_sub = true;
$seen_sub = array();
for ($i = 0; $i < 300; $i++) {
    foreach (array('toman', 'rial') as $u) {
        $d = viracard_allocate_amount($base, array(), true, 100, 900, $u, 'subtract');
        $scale = $u === 'rial' ? 1 : 10;
        $seen_sub[$d['expected']] = true;
        if (!$d['ok'] || $d['expected'] >= $base || $d['expected'] < $base - 900 * $scale || $d['expected'] > $base - 100 * $scale
            || $d['offset'] !== $d['expected'] - $base || $d['offset'] >= 0 || $d['expected'] % $scale !== 0) {
            $ok_sub = false;
        }
    }
}
check('subtract mode is strictly below the base and inside [base-max, base-min]', $ok_sub && count($seen_sub) > 5);
$plain_sub = viracard_allocate_amount($base, array(), false, 100, 900, 'toman', 'subtract');
check('subtract with unique off stays exact', $plain_sub['expected'] === $base && $plain_sub['offset'] === 0);

// تصادم: همهٔ مبلغ‌های کاهشی جز یکی گرفته شده‌اند
$taken = array();
for ($off = 1000; $off <= 9000; $off += 10) {
    if ($off !== 4320) {
        $taken[] = $base - $off;
    }
}
$collide_ok = true;
for ($i = 0; $i < 100; $i++) {
    $c = viracard_allocate_amount($base, $taken, true, 100, 900, 'toman', 'subtract');
    if (!$c['ok'] || $c['expected'] !== $base - 4320) {
        $collide_ok = false;
    }
}
check('subtract mode skips amounts already taken', $collide_ok);
$taken[] = $base - 4320;
$full = viracard_allocate_amount($base, $taken, true, 100, 900, 'toman', 'subtract');
check('subtract mode fails when every candidate is taken', $full['ok'] === false);

// کف امن
$floor_ok = true;
foreach (array(array(500, 'rial'), array(999, 'rial'), array(1500, 'toman'), array(50, 'toman'), array(1099, 'rial')) as $case) {
    $t = viracard_allocate_amount($case[0], array(), true, 100, 900, $case[1], 'subtract');
    if (!$t['ok'] || $t['expected'] !== $case[0] || $t['offset'] !== 0) {
        $floor_ok = false;
    }
}
check('subtract falls back to the base when the base is too small', $floor_ok);
$partial_ok = true;
for ($i = 0; $i < 300; $i++) {
    $t = viracard_allocate_amount(5000, array(), true, 100, 900, 'toman', 'subtract');
    if (!$t['ok'] || $t['expected'] < 1000 || $t['expected'] >= 5000 || $t['expected'] > 4000) {
        $partial_ok = false;
    }
}
check('subtract never drops below 1000 rial when the range is partly too deep', $partial_ok);
$edge = viracard_allocate_amount(2000, array(), true, 100, 900, 'toman', 'subtract');
check('subtract can land exactly on 1000 rial', $edge['ok'] && $edge['expected'] === 1000);
$neg = viracard_allocate_amount(0, array(), true, 100, 900, 'toman', 'subtract');
check('zero base is rejected in subtract mode', $neg['ok'] === false);

$now = 1700000000;
$order = array(
    'id' => 7,
    'expected_rial' => 1502370,
    'created' => $now - 600,
    'expires' => $now + 600,
    'match_until' => $now + 600,
    'card_last4' => '5670',
    'tracking' => '',
    'state' => 'awaiting',
);
$deposit = array(
    'rial' => 1502370,
    'occurred_at' => $now - 30,
    'tracking' => '',
    'card_last4' => '5670',
    'sms_card_last4' => '5670',
);
$match = viracard_match_deposit($deposit, array($order), $now);
check('exact match', $match['status'] === 'matched' && $match['order']['id'] === 7);
$deposit['sms_card_last4'] = '1111';
$deposit['card_last4'] = '';
$wrong = viracard_match_deposit($deposit, array($order), $now);
check('other card rejected', $wrong['status'] === 'none');
$deposit['card_last4'] = '5670';
$payer_only = viracard_match_deposit($deposit, array($order), $now);
check('payer last4 does not block the shop card', $payer_only['status'] === 'matched');
$deposit['card_last4'] = '';
check('deposit before the order is not reused', viracard_inbox_can_bind(array('occurred_at' => $now - 900), $order) === false);
check('deposit after the order can bind', viracard_inbox_can_bind(array('occurred_at' => $now - 30), $order));
$deposit['sms_card_last4'] = '';
$deposit['card_last4'] = '';
$deposit['tracking'] = 'ABC123';
$order['tracking'] = 'ZZZ999';
$track = viracard_match_deposit($deposit, array($order), $now);
check('tracking conflict rejected', $track['status'] === 'none');
$order['tracking'] = '';
$one_side = viracard_match_deposit($deposit, array($order), $now);
check('tracking on one side still matches', $one_side['status'] === 'matched');
$second = $order;
$second['id'] = 8;
$ambiguous = viracard_match_deposit($deposit, array($order, $second), $now);
check('two orders are ambiguous', $ambiguous['status'] === 'ambiguous');
$deposit['occurred_at'] = $now - 5000;
$late = viracard_match_deposit($deposit, array($order), $now);
check('old deposit rejected', $late['status'] === 'none');

$parts = viracard_money_parts(1502370, 'toman');
check('toman display', $parts['copy'] === '150237' && $parts['unit'] === 'تومان');
$rial = viracard_money_parts(1502370, 'rial');
check('rial display', $rial['copy'] === '1502370' && $rial['unit'] === 'ریال');


// پاک‌سازی تنظیمات جهت مبلغ یکتا (با جایگزین‌های سادهٔ توابع وردپرس)
function sanitize_text_field($v) { return trim((string) $v); }
function sanitize_textarea_field($v) { return trim((string) $v); }
function wp_unslash($v) { return $v; }
function sanitize_key($v) { return strtolower(preg_replace('/[^a-z0-9_\-]/', '', (string) $v)); }
class WP_Error {
    public $message; public $data;
    public function __construct($code = '', $message = '', $data = null) { $this->message = $message; $this->data = $data; }
    public function get_error_message() { return $this->message; }
    public function get_error_data() { return $this->data; }
}
require dirname(__DIR__) . '/includes/viracard-banks.php';
require dirname(__DIR__) . '/includes/class-viracard-plugin.php';
require dirname(__DIR__) . '/includes/class-viracard-settings.php';
$defaults = ViraCard_Plugin::defaults();
check('default unique direction is add', $defaults['unique_direction'] === 'add');
$form = array_merge($defaults, array('cards' => array()));
$prev = $defaults;
$r1 = ViraCard_Settings::sanitize(array_merge($form, array('unique_direction' => 'subtract')), $prev);
check('sanitize keeps subtract', is_array($r1) && $r1['unique_direction'] === 'subtract');
$r2 = ViraCard_Settings::sanitize(array_merge($form, array('unique_direction' => 'add')), array_merge($prev, array('unique_direction' => 'subtract')));
check('sanitize keeps add', is_array($r2) && $r2['unique_direction'] === 'add');
$r3 = ViraCard_Settings::sanitize(array_merge($form, array('unique_direction' => 'DROP')), $prev);
check('sanitize turns invalid direction into add', is_array($r3) && $r3['unique_direction'] === 'add');
$form_without = $form;
unset($form_without['unique_direction']);
$r4 = ViraCard_Settings::sanitize($form_without, array_merge($prev, array('unique_direction' => 'subtract')));
check('sanitize without the field keeps the previous direction', is_array($r4) && $r4['unique_direction'] === 'subtract');

if ($failed > 0) {
    fwrite(STDERR, "$failed failed\n");
    exit(1);
}
echo "all passed\n";
