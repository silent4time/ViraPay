<?php
if (!defined('ABSPATH')) {
    exit;
}

class ViraCard_Payment {
    public static function maybe_render() {
        if (!isset($_GET['viracard_pay'])) {
            return;
        }
        $order = ViraCard_Orders::order_from_request('get');
        if (!$order) {
            status_header(404);
            header('Content-Type: text/html; charset=utf-8');
            echo '<!DOCTYPE html><html lang="fa" dir="rtl"><body style="font-family:Tahoma">سفارش پیدا نشد.</body></html>';
            exit;
        }
        nocache_headers();
        header('Content-Type: text/html; charset=utf-8');
        header('Referrer-Policy: no-referrer');
        header('X-Frame-Options: DENY');
        ViraCard_Orders::maybe_expire($order);
        $order = wc_get_order($order->get_id());
        echo self::document($order);
        exit;
    }

    public static function document($order) {
        $settings = ViraCard_Plugin::settings();
        $state = (string) $order->get_meta('_viracard_state');
        $unit = (string) $order->get_meta('_viracard_unit');
        if ($unit !== 'rial' && $unit !== 'toman') {
            $unit = $settings['amount_unit'];
        }
        $money = viracard_money_parts((int) $order->get_meta('_viracard_expected_rial'), $unit);
        $card = null;
        $card_id = (string) $order->get_meta('_viracard_card_id');
        foreach (viracard_enabled_cards($settings) as $item) {
            if ($item['id'] === $card_id) {
                $card = $item;
            }
        }
        $choose = array();
        if (!$card && ($card_id === '' || $settings['card_strategy'] === 'choose')) {
            foreach (viracard_enabled_cards($settings) as $item) {
                $bank = viracard_bank($item['bank']);
                $choose[] = array(
                    'id' => $item['id'],
                    'c1' => $bank['c1'],
                    'c2' => $bank['c2'],
                    'bank' => $bank['name'],
                    'mask' => viracard_mask_card($item['number']),
                    'holder' => $item['holder'],
                );
            }
        }
        $bank = $card ? viracard_bank($card['bank']) : viracard_bank('other');
        $flash = ViraCard_Orders::take_flash($order);
        $base = plugins_url('assets/', VIRACARD_FILE);
        $key = $order->get_order_key();
        return viracard_payment_document(array(
            'title' => 'پرداخت سفارش ' . $order->get_order_number(),
            'css_fonts' => $base . 'css/fonts.css',
            'css_ui' => $base . 'css/ui.css',
            'css_pay' => $base . 'css/pay.css',
            'js_pay' => $base . 'js/pay.js',
            'expires_at' => (int) $order->get_meta('_viracard_expires'),
            'now' => time(),
            'status_url' => add_query_arg(array('order_id' => $order->get_id(), 'key' => $key), rest_url('viracard/v1/status')),
            'state' => $state,
            'order_no' => $order->get_order_number(),
            'flash' => isset($flash['text']) ? $flash['text'] : '',
            'flash_type' => isset($flash['type']) ? $flash['type'] : '',
            'amount' => $money['primary'],
            'unit_label' => $money['unit'],
            'amount_secondary' => $money['secondary'],
            'amount_hint' => $money['hint'],
            'amount_copy' => $money['copy'],
            'unique_applied' => (int) $order->get_meta('_viracard_base_rial') > 0
                && (int) $order->get_meta('_viracard_expected_rial') !== (int) $order->get_meta('_viracard_base_rial'),
            'choose' => $card ? array() : $choose,
            'pick_action' => admin_url('admin-post.php'),
            'order_id' => $order->get_id(),
            'order_key' => $key,
            'form_token' => (string) $order->get_meta('_viracard_form'),
            'card_copy' => $card ? $card['number'] : '',
            'bank_c1' => $bank['c1'],
            'bank_c2' => $bank['c2'],
            'bank_name' => $bank['name'],
            'card_spaced' => $card ? viracard_format_card($card['number']) : '',
            'holder' => $card ? $card['holder'] : '',
            'card_last4' => $card ? substr($card['number'], -4) : '',
            'sheba_copy' => $card && !empty($card['iban']) ? $card['iban'] : '',
            'sheba_spaced' => $card && !empty($card['iban']) ? viracard_format_sheba($card['iban']) : '',
            'receipt_mode' => $settings['receipt_mode'],
            'tracking_mode' => $settings['tracking_mode'],
            'proof_action' => admin_url('admin-post.php'),
            'tracking_value' => (string) $order->get_meta('_viracard_tracking'),
            'has_receipt' => (string) $order->get_meta('_viracard_receipt') !== '',
            'received_url' => $order->get_checkout_order_received_url(),
            'instructions' => $settings['instructions'],
        ));
    }
}
