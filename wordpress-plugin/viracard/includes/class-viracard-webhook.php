<?php
if (!defined('ABSPATH')) {
    exit;
}

class ViraCard_Webhook {
    public static function register() {
        register_rest_route('viracard/v1', '/hook', array(
            'methods' => 'POST',
            'callback' => array(__CLASS__, 'hook'),
            'permission_callback' => '__return_true',
        ));
        register_rest_route('viracard/v1', '/status', array(
            'methods' => 'GET',
            'callback' => array(__CLASS__, 'status'),
            'permission_callback' => '__return_true',
        ));
        register_rest_route('viracard/v1', '/order', array(
            'methods' => 'POST',
            'callback' => array(__CLASS__, 'software_order'),
            'permission_callback' => '__return_true',
        ));
    }

    public static function hook(WP_REST_Request $request) {
        if (!viracard_rate_ok('hook-' . viracard_remote_ip(), 60, 60)) {
            ViraCard_Log::add('hook', 'limited', 'درخواست بیش از حد از یک نشانی');
            return new WP_REST_Response(array('ok' => false, 'error' => 'limited'), 429);
        }
        $settings = ViraCard_Plugin::settings();
        $raw = (string) $request->get_body();
        $seen = array();
        $event_id = (string) $request->get_header('x-virapay-id');
        if ($event_id !== '' && get_transient('viracard_evt_' . $event_id)) {
            $seen[$event_id] = true;
        }
        $check = viracard_verify_webhook(
            $settings['api_token'],
            (string) $request->get_header('authorization'),
            (string) $request->get_header('x-virapay-timestamp'),
            $event_id,
            (string) $request->get_header('x-virapay-signature'),
            $raw,
            time(),
            $seen
        );
        if (!$check['ok']) {
            if ($check['error'] === 'replay') {
                return new WP_REST_Response(array('ok' => true, 'result' => 'duplicate'), 200);
            }
            ViraCard_Log::add('hook', $check['error'], 'امضای ویراپِی پذیرفته نشد');
            return new WP_REST_Response(array('ok' => false, 'error' => 'unauthorized'), 401);
        }
        $data = json_decode($raw, true);
        if (!is_array($data)) {
            ViraCard_Log::add('hook', 'json', 'بدنهٔ JSON نامعتبر بود');
            return new WP_REST_Response(array('ok' => false, 'error' => 'json'), 400);
        }
        $event = isset($data['event']) ? (string) $data['event'] : '';
        if ($event === 'ping') {
            if ((isset($data['source']) ? $data['source'] : '') === 'virapay') {
                update_option('viracard_last_ping', array(
                    't' => time(),
                    'store' => isset($data['store']) ? sanitize_text_field((string) $data['store']) : '',
                ), false);
                $mode = isset($data['amount_mode']) ? (string) $data['amount_mode'] : '';
                if ($mode === 'fixed' || $mode === 'unique') {
                    $settings = ViraCard_Plugin::settings();
                    $settings['unique_amount'] = $mode === 'unique' ? 'yes' : 'no';
                    update_option('viracard_settings', $settings, false);
                }
                ViraCard_Log::add('ping', 'ok', 'پینگ ویراپِی');
            }
            self::remember($event_id);
            return new WP_REST_Response(array('ok' => true, 'event' => 'ping'), 200);
        }
        if ($event !== 'payment') {
            ViraCard_Log::add('hook', 'event', 'رویداد ناشناخته');
            return new WP_REST_Response(array('ok' => false, 'error' => 'event'), 400);
        }
        $deposit = self::deposit_from($data);
        if ($deposit === null) {
            ViraCard_Log::add('payment', 'invalid', 'مبلغ یا شناسهٔ پیامک نامعتبر بود');
            return new WP_REST_Response(array('ok' => false, 'error' => 'payment'), 400);
        }
        $result = ViraCard_Orders::ingest($deposit);
        ViraCard_Log::add('payment', $result['result'], $result['detail'], $result['order_id'], $deposit['sms_id']);
        self::remember($event_id);
        return new WP_REST_Response(array(
            'ok' => true,
            'event' => 'payment',
            'result' => $result['result'],
            'order_id' => $result['order_id'],
        ), 200);
    }

    private static function remember($event_id) {
        if ($event_id !== '') {
            set_transient('viracard_evt_' . $event_id, 1, 10 * MINUTE_IN_SECONDS);
        }
    }

    public static function deposit_from(array $data) {
        $rial = isset($data['rial']) ? (int) $data['rial'] : 0;
        $sms = isset($data['sms_id']) ? (string) $data['sms_id'] : '';
        if ($rial <= 0 || $rial > 1000000000000 || !preg_match('/^[A-Za-z0-9_.:-]{1,80}$/', $sms)) {
            return null;
        }
        $last4 = isset($data['card_last4']) ? viracard_digits($data['card_last4']) : '';
        $sms_last4 = isset($data['sms_card_last4']) ? viracard_digits($data['sms_card_last4']) : '';
        $payer = isset($data['payer_last4']) ? viracard_digits($data['payer_last4']) : '';
        return array(
            'sms_id' => $sms,
            'rial' => $rial,
            'occurred_at' => isset($data['occurred_at']) ? (int) $data['occurred_at'] : 0,
            'received_at' => time(),
            'tracking' => isset($data['tracking']) ? viracard_ref($data['tracking']) : '',
            'card_last4' => strlen($last4) >= 4 ? substr($last4, -4) : '',
            'sms_card_last4' => strlen($sms_last4) >= 4 ? substr($sms_last4, -4) : '',
            'payer_last4' => strlen($payer) >= 4 ? substr($payer, -4) : '',
            'sender' => isset($data['sender']) ? sanitize_text_field(substr((string) $data['sender'], 0, 40)) : '',
            'store' => isset($data['store']) ? sanitize_text_field(substr((string) $data['store'], 0, 80)) : '',
        );
    }

    public static function status(WP_REST_Request $request) {
        if (!viracard_rate_ok('status-' . viracard_remote_ip(), 40, 60)) {
            return new WP_REST_Response(array('ok' => false), 429);
        }
        $order = ViraCard_Orders::order_from_request('get');
        if (!$order) {
            return new WP_REST_Response(array('ok' => false), 404);
        }
        ViraCard_Orders::maybe_expire($order);
        $order = wc_get_order($order->get_id());
        $state = (string) $order->get_meta('_viracard_state');
        return new WP_REST_Response(array(
            'ok' => true,
            'state' => $state,
            'label' => viracard_state_label($state),
            'paid' => $state === 'paid',
            'device' => (string) $order->get_meta('_viracard_device'),
            'kind' => (string) $order->get_meta('_viracard_kind'),
            'redirect' => $state === 'paid' ? $order->get_checkout_order_received_url() : '',
        ), 200);
    }

    public static function software_order(WP_REST_Request $request) {
        if (!viracard_rate_ok('soft-' . viracard_remote_ip(), 20, 60)) {
            return new WP_REST_Response(array('ok' => false, 'error' => 'limited'), 429);
        }
        $settings = ViraCard_Plugin::settings();
        $token = isset($settings['software_token']) ? trim((string) $settings['software_token']) : '';
        $given = self::bearer($request);
        if (strlen($token) < 16 || $given === '' || !hash_equals($token, $given)) {
            return new WP_REST_Response(array('ok' => false, 'error' => 'unauthorized'), 401);
        }
        $data = json_decode((string) $request->get_body(), true);
        if (!is_array($data)) {
            return new WP_REST_Response(array('ok' => false, 'error' => 'json'), 400);
        }
        $opened = ViraCard_Orders::open_external($data);
        if (is_wp_error($opened)) {
            return new WP_REST_Response(array('ok' => false, 'error' => $opened->get_error_code()), 400);
        }
        $order = $opened['order'];
        $card = $opened['card'];
        $key = $order->get_order_key();
        return new WP_REST_Response(array(
            'ok' => true,
            'order_id' => (int) $order->get_id(),
            'key' => $key,
            'rial' => (int) $order->get_meta('_viracard_expected_rial'),
            'base_rial' => (int) $order->get_meta('_viracard_base_rial'),
            'unique_amount' => $settings['unique_amount'] === 'yes',
            'unique_direction' => isset($settings['unique_direction']) && $settings['unique_direction'] === 'subtract' ? 'subtract' : 'add',
            'unique_applied' => (int) $order->get_meta('_viracard_base_rial') > 0
                && (int) $order->get_meta('_viracard_expected_rial') !== (int) $order->get_meta('_viracard_base_rial'),
            'card' => $card ? $card['number'] : '',
            'holder' => $card ? $card['holder'] : '',
            'expires' => (int) $order->get_meta('_viracard_expires'),
            'device' => (string) $order->get_meta('_viracard_device'),
            'kind' => (string) $order->get_meta('_viracard_kind'),
            'status_url' => add_query_arg(array(
                'order_id' => $order->get_id(),
                'key' => $key,
            ), rest_url('viracard/v1/status')),
        ), 200);
    }

    private static function bearer(WP_REST_Request $request) {
        $header = trim((string) $request->get_header('authorization'));
        if (stripos($header, 'bearer ') === 0) {
            return trim(substr($header, 7));
        }
        $alt = trim((string) $request->get_header('x-viracard-token'));
        return $alt;
    }

    public static function probe() {
        $settings = ViraCard_Plugin::settings();
        $token = trim((string) $settings['api_token']);
        if (strlen($token) < 16) {
            return array('ok' => false, 'message' => 'اول توکن را ذخیره کنید. توکن باید دست‌کم ۱۶ نویسه باشد.');
        }
        $payload = array('event' => 'ping', 'source' => 'viracard-selftest', 'store' => '');
        $raw = wp_json_encode($payload);
        $stamp = (string) time();
        $id = bin2hex(random_bytes(16));
        $response = wp_remote_post(rest_url('viracard/v1/hook'), array(
            'timeout' => 15,
            'headers' => array(
                'Content-Type' => 'application/json; charset=utf-8',
                'Authorization' => 'Bearer ' . $token,
                'X-ViraPay-Timestamp' => $stamp,
                'X-ViraPay-Id' => $id,
                'X-ViraPay-Signature' => viracard_sign($token, $stamp, $id, $raw),
            ),
            'body' => $raw,
        ));
        if (is_wp_error($response)) {
            return array('ok' => false, 'message' => 'سایت به نشانی خودش وصل نشد. مسیر REST را بررسی کنید.');
        }
        $code = (int) wp_remote_retrieve_response_code($response);
        if ($code === 200) {
            return array('ok' => true, 'message' => 'مسیر و امضا درست است. پینگ واقعی وقتی می‌رسد که درگاه ویراپِی روشن باشد.');
        }
        return array('ok' => false, 'message' => 'پاسخ مسیر ' . $code . ' بود. توکن ذخیره‌شده و امضا را دوباره بررسی کنید.');
    }
}
