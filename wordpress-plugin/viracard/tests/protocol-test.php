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

if ($failed > 0) {
    fwrite(STDERR, "$failed failed\n");
    exit(1);
}
echo "all passed\n";
