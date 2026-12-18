<?php
/**
 * Amount allocation and deposit-to-order matching. No WordPress calls.
 */
if (!defined('ABSPATH')) {
    exit;
}

/**
 * @param int[] $used_rials
 * @return array{ok:bool,expected:int,offset:int}
 */
function viracard_allocate_amount($base_rial, array $used_rials, $unique, $min, $max, $unit, $direction = 'add') {
    $base = (int) $base_rial;
    if ($base <= 0) {
        return array('ok' => false, 'expected' => 0, 'offset' => 0);
    }
    if (!$unique) {
        return array('ok' => true, 'expected' => $base, 'offset' => 0);
    }
    $min = (int) $min;
    $max = (int) $max;
    if ($min < 1) {
        $min = 1;
    }
    if ($max < $min) {
        $swap = $min;
        $min = $max;
        $max = $swap;
    }
    if ($max > 50000) {
        $max = 50000;
    }
    $scale = $unit === 'rial' ? 1 : 10;
    $min *= $scale;
    $max *= $scale;
    $used = array();
    foreach ($used_rials as $rial) {
        $used[(int) $rial] = true;
    }
    $subtract = $direction === 'subtract';
    // در حالت کاهش، مبلغ پرداختی هرگز نباید از ۱۰۰۰ ریال کمتر شود.
    $floor = 1000;
    if ($subtract && $base - $min < $floor) {
        // مبلغ پایه خیلی کوچک است؛ همان مبلغ پایه بدون تخفیف.
        return array('ok' => true, 'expected' => $base, 'offset' => 0);
    }
    if ($subtract) {
        // سقف کاهش را طوری محدود کن که مبلغ از کف امن پایین‌تر نرود.
        $room = $base - $floor;
        if ($max > $room) {
            $max = intdiv($room, $scale) * $scale;
        }
        if ($max < $min) {
            return array('ok' => true, 'expected' => $base, 'offset' => 0);
        }
    }
    $low = intdiv($min, $scale);
    $high = intdiv($max, $scale);
    for ($try = 0; $try < 40; $try++) {
        $offset = random_int($low, $high) * $scale;
        $expected = $subtract ? $base - $offset : $base + $offset;
        if ($subtract && $expected < $floor) {
            continue;
        }
        if (!isset($used[$expected])) {
            return array('ok' => true, 'expected' => $expected, 'offset' => $subtract ? -$offset : $offset);
        }
    }
    for ($offset = $min; $offset <= $max; $offset += $scale) {
        $expected = $subtract ? $base - $offset : $base + $offset;
        if ($subtract && $expected < $floor) {
            continue;
        }
        if (!isset($used[$expected])) {
            return array('ok' => true, 'expected' => $expected, 'offset' => $subtract ? -$offset : $offset);
        }
    }
    return array('ok' => false, 'expected' => 0, 'offset' => 0);
}

function viracard_deposit_last4(array $deposit) {
    $sms = isset($deposit['sms_card_last4']) ? viracard_digits($deposit['sms_card_last4']) : '';
    $configured = isset($deposit['card_last4']) ? viracard_digits($deposit['card_last4']) : '';
    if (strlen($configured) >= 4) {
        return substr($configured, -4);
    }
    if (strlen($sms) >= 4) {
        return substr($sms, -4);
    }
    return '';
}

function viracard_inbox_can_bind(array $deposit, array $order) {
    $when = (int) (isset($deposit['occurred_at']) ? $deposit['occurred_at'] : 0);
    if ($when <= 0) {
        $when = (int) (isset($deposit['received_at']) ? $deposit['received_at'] : 0);
    }
    $created = (int) (isset($order['created']) ? $order['created'] : 0);
    if ($when > 0 && $created > 0 && $when < $created) {
        return false;
    }
    return true;
}

/**
 * @param array $deposit rial, occurred_at, received_at, tracking, card_last4, sms_card_last4
 * @param array $orders  id, expected_rial, created, expires, match_until, card_last4, tracking, state
 * @return array{status:string,order:?array,orders:array,reason:string}
 */
function viracard_match_deposit(array $deposit, array $orders, $now, $skew = 180) {
    $rial = (int) (isset($deposit['rial']) ? $deposit['rial'] : 0);
    $when = (int) (isset($deposit['occurred_at']) ? $deposit['occurred_at'] : 0);
    if ($when <= 0) {
        $when = (int) (isset($deposit['received_at']) ? $deposit['received_at'] : $now);
    }
    $dest = viracard_deposit_last4($deposit);
    $track = isset($deposit['tracking']) ? viracard_ref($deposit['tracking']) : '';
    $found = array();
    foreach ($orders as $order) {
        $state = isset($order['state']) ? (string) $order['state'] : '';
        if ($state !== 'awaiting' && $state !== 'review') {
            continue;
        }
        if ((int) $order['expected_rial'] !== $rial) {
            continue;
        }
        $created = (int) $order['created'];
        $expires = (int) $order['expires'];
        $until = isset($order['match_until']) ? (int) $order['match_until'] : $expires;
        if ($until > $expires) {
            $until = $expires;
        }
        if ($when < $created - (int) $skew) {
            continue;
        }
        if ($when > $until) {
            continue;
        }
        $order_last4 = isset($order['card_last4']) ? viracard_digits($order['card_last4']) : '';
        if (strlen($order_last4) >= 4) {
            $order_last4 = substr($order_last4, -4);
        } else {
            $order_last4 = '';
        }
        if ($dest !== '' && $order_last4 !== '' && $dest !== $order_last4) {
            continue;
        }
        $order_track = isset($order['tracking']) ? viracard_ref($order['tracking']) : '';
        if ($track !== '' && $order_track !== '' && $track !== $order_track) {
            continue;
        }
        $found[] = $order;
    }
    if (count($found) === 1) {
        return array('status' => 'matched', 'order' => $found[0], 'orders' => $found, 'reason' => '');
    }
    if (count($found) > 1) {
        return array('status' => 'ambiguous', 'order' => null, 'orders' => $found, 'reason' => 'چند سفارش با همین مبلغ باز است.');
    }
    return array('status' => 'none', 'order' => null, 'orders' => array(), 'reason' => '');
}
