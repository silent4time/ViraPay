<?php
if (!defined('ABSPATH')) {
    exit;
}

class ViraCard_Orders {
    public static function prepare($order) {
        if (!is_a($order, 'WC_Order')) {
            return new WP_Error('viracard', 'سفارش پیدا نشد.');
        }
        $settings = ViraCard_Plugin::settings();
        $cards = viracard_enabled_cards($settings);
        if (!$cards) {
            return new WP_Error('viracard_card', 'کارت فعالی برای ویراکارت تنظیم نشده است.');
        }
        $base = viracard_major_to_rial($order->get_total(), $settings['amount_unit']);
        if ($base <= 0) {
            return new WP_Error('viracard_amount', 'مبلغ سفارش برای کارت‌به‌کارت معتبر نیست.');
        }
        $used = array();
        foreach (self::open_snapshots() as $row) {
            if ((int) $row['id'] === (int) $order->get_id()) {
                continue;
            }
            $used[] = (int) $row['expected_rial'];
        }
        $alloc = viracard_allocate_amount(
            $base,
            $used,
            $settings['unique_amount'] === 'yes',
            (int) $settings['unique_min'],
            (int) $settings['unique_max'],
            $settings['amount_unit'],
            isset($settings['unique_direction']) && $settings['unique_direction'] === 'subtract' ? 'subtract' : 'add'
        );
        if (!$alloc['ok']) {
            return new WP_Error('viracard_amount', 'برای این مبلغ دنبالهٔ یکتا پیدا نشد. چند دقیقهٔ بعد دوباره تلاش کنید.');
        }
        $card = self::assign_card($settings, $cards);
        $now = time();
        $window = max(5, min(180, (int) $settings['time_window'])) * 60;
        $timeout = max(5, min(180, (int) $settings['order_timeout'])) * 60;
        $order->set_payment_method('viracard');
        $order->set_payment_method_title($settings['title']);
        $order->update_meta_data('_viracard_state', 'awaiting');
        $order->update_meta_data('_viracard_expected_rial', $alloc['expected']);
        $order->update_meta_data('_viracard_offset_rial', $alloc['offset']);
        $order->update_meta_data('_viracard_base_rial', $base);
        $order->update_meta_data('_viracard_created', $now);
        $order->update_meta_data('_viracard_expires', $now + $timeout);
        $order->update_meta_data('_viracard_match_until', $now + min($window, $timeout));
        $order->update_meta_data('_viracard_form', bin2hex(random_bytes(16)));
        $order->update_meta_data('_viracard_unit', $settings['amount_unit']);
        if ($card) {
            $order->update_meta_data('_viracard_card_id', $card['id']);
            $order->update_meta_data('_viracard_card_last4', substr($card['number'], -4));
        } else {
            $order->update_meta_data('_viracard_card_id', '');
            $order->update_meta_data('_viracard_card_last4', '');
        }
        $order->update_status('on-hold', 'ویراکارت: در انتظار واریز کارت‌به‌کارت.');
        $order->save();
        self::try_for_order($order);
        if (function_exists('WC') && WC()->cart) {
            WC()->cart->empty_cart();
        }
        return true;
    }

    /**
     * An order opened by software on any device. The deposit still matches this site shop.
     *
     * @param array $args title, rial, device, kind
     * @return array|WP_Error
     */
    public static function open_external(array $args) {
        if (!function_exists('wc_create_order')) {
            return new WP_Error('viracard_store', 'ووکامرس آماده نیست.');
        }
        $title = sanitize_text_field(isset($args['title']) ? (string) $args['title'] : '');
        $device = isset($args['device']) ? (string) $args['device'] : '';
        $kind = isset($args['kind']) ? (string) $args['kind'] : 'buy';
        $rial = isset($args['rial']) ? (int) $args['rial'] : 0;
        if ($title === '' || strlen($title) > 80) {
            return new WP_Error('viracard_title', 'عنوان سفارش لازم است.');
        }
        if (!preg_match('/^[A-Za-z0-9_.:@-]{8,80}$/', $device)) {
            return new WP_Error('viracard_device', 'شناسهٔ دستگاه درست نیست.');
        }
        if ($kind !== 'buy' && $kind !== 'renew') {
            return new WP_Error('viracard_kind', 'نوع سفارش باید خرید یا تمدید باشد.');
        }
        if ($rial < 1000 || $rial > 1000000000000) {
            return new WP_Error('viracard_amount', 'مبلغ سفارش معتبر نیست.');
        }
        $settings = ViraCard_Plugin::settings();
        $unit = $settings['amount_unit'] === 'rial' ? 'rial' : 'toman';
        $major = $unit === 'rial' ? $rial : round($rial / 10, 2);
        $order = wc_create_order(array('status' => 'pending'));
        if (is_wp_error($order) || !$order) {
            return new WP_Error('viracard_order', 'سفارش ساخته نشد.');
        }
        $fee = new WC_Order_Item_Fee();
        $fee->set_name($title);
        $fee->set_total($major);
        $fee->set_tax_status('none');
        $order->add_item($fee);
        $order->calculate_totals();
        $order->update_meta_data('_viracard_device', $device);
        $order->update_meta_data('_viracard_origin', 'software');
        $order->update_meta_data('_viracard_kind', $kind);
        $order->add_order_note('سفارش از نرم‌افزار. دستگاه: ' . $device);
        $order->save();
        $ready = self::prepare($order);
        if (is_wp_error($ready)) {
            $order->update_status('cancelled', 'ویراکارت: سفارش نرم‌افزار ساخته نشد.');
            return $ready;
        }
        $order = wc_get_order($order->get_id());
        $card_id = (string) $order->get_meta('_viracard_card_id');
        if ($card_id === '') {
            $cards = viracard_enabled_cards($settings);
            if ($cards) {
                $card_id = $cards[0]['id'];
                $order->update_meta_data('_viracard_card_id', $card_id);
                $order->update_meta_data('_viracard_card_last4', substr($cards[0]['number'], -4));
                $order->save();
            }
        }
        $card = null;
        foreach (viracard_enabled_cards($settings) as $row) {
            if ($row['id'] === $card_id) {
                $card = $row;
                break;
            }
        }
        return array('order' => $order, 'card' => $card);
    }

    public static function pay_url($order) {
        return add_query_arg(
            array(
                'viracard_pay' => $order->get_id(),
                'key' => $order->get_order_key(),
            ),
            home_url('/')
        );
    }

    public static function assign_card(array $settings, array $cards) {
        $strategy = isset($settings['card_strategy']) ? $settings['card_strategy'] : 'rotate';
        if ($strategy === 'choose') {
            return null;
        }
        if ($strategy === 'fixed') {
            foreach ($cards as $card) {
                if ($card['id'] === $settings['fixed_card']) {
                    return $card;
                }
            }
            return $cards[0];
        }
        if ($strategy === 'random') {
            return $cards[random_int(0, count($cards) - 1)];
        }
        $index = (int) get_option('viracard_rotate', 0);
        $card = $cards[$index % count($cards)];
        update_option('viracard_rotate', $index + 1, false);
        return $card;
    }

    public static function snapshot($order) {
        return array(
            'id' => (int) $order->get_id(),
            'expected_rial' => (int) $order->get_meta('_viracard_expected_rial'),
            'created' => (int) $order->get_meta('_viracard_created'),
            'expires' => (int) $order->get_meta('_viracard_expires'),
            'match_until' => (int) $order->get_meta('_viracard_match_until'),
            'card_last4' => (string) $order->get_meta('_viracard_card_last4'),
            'tracking' => (string) $order->get_meta('_viracard_tracking'),
            'state' => (string) $order->get_meta('_viracard_state'),
        );
    }

    public static function open_snapshots() {
        if (!function_exists('wc_get_orders')) {
            return array();
        }
        $list = wc_get_orders(array(
            'status' => array('on-hold'),
            'payment_method' => 'viracard',
            'limit' => 80,
            'orderby' => 'date',
            'order' => 'ASC',
            'return' => 'objects',
        ));
        $out = array();
        if (!is_array($list)) {
            return $out;
        }
        foreach ($list as $order) {
            $snap = self::snapshot($order);
            if ($snap['state'] === 'awaiting' || $snap['state'] === 'review') {
                $out[] = $snap;
            }
        }
        return $out;
    }

    public static function seen($sms_id) {
        $seen = get_option('viracard_seen_sms', array());
        return is_array($seen) && isset($seen[(string) $sms_id]);
    }

    public static function mark_seen($sms_id) {
        $seen = get_option('viracard_seen_sms', array());
        if (!is_array($seen)) {
            $seen = array();
        }
        $seen[(string) $sms_id] = time();
        if (count($seen) > 400) {
            asort($seen);
            $seen = array_slice($seen, -300, null, true);
        }
        update_option('viracard_seen_sms', $seen, false);
    }

    public static function inbox() {
        $rows = get_option('viracard_deposits', array());
        return is_array($rows) ? $rows : array();
    }

    public static function save_inbox(array $rows) {
        update_option('viracard_deposits', array_slice(array_values($rows), -80), false);
    }

    public static function ingest(array $deposit) {
        $sms = (string) $deposit['sms_id'];
        if ($sms === '' || self::seen($sms)) {
            return array('result' => 'duplicate', 'order_id' => 0, 'detail' => 'این پیامک قبلاً ثبت شده است.');
        }
        $result = self::apply_deposit($deposit);
        self::mark_seen($sms);
        return $result;
    }

    public static function apply_deposit(array $deposit) {
        $match = viracard_match_deposit($deposit, self::open_snapshots(), time());
        if ($match['status'] === 'matched') {
            $order = wc_get_order($match['order']['id']);
            if ($order) {
                self::finish_match($order, $deposit);
                self::store_row($deposit, 'applied', (int) $order->get_id());
                $state = (string) $order->get_meta('_viracard_state');
                return array(
                    'result' => $state === 'paid' ? 'paid' : 'review',
                    'order_id' => (int) $order->get_id(),
                    'detail' => $state === 'paid' ? 'سفارش پرداخت‌شده شد.' : 'واریز جور شد و منتظر بررسی است.',
                );
            }
        }
        if ($match['status'] === 'ambiguous') {
            foreach ($match['orders'] as $row) {
                $order = wc_get_order($row['id']);
                if (!$order) {
                    continue;
                }
                $order->update_meta_data('_viracard_state', 'review');
                $order->save();
                $order->add_order_note('ویراکارت: چند سفارش با این مبلغ باز بود. تأیید خودکار انجام نشد.');
                ViraCard_Notify::send($order, 'review');
            }
            self::store_row($deposit, 'ambiguous', 0);
            return array('result' => 'ambiguous', 'order_id' => 0, 'detail' => $match['reason']);
        }
        self::store_row($deposit, 'open', 0);
        return array('result' => 'waiting', 'order_id' => 0, 'detail' => 'سفارش بازی با این مبلغ پیدا نشد. واریز نگه داشته شد.');
    }

    public static function try_for_order($order) {
        if (!is_a($order, 'WC_Order')) {
            return;
        }
        $rows = self::inbox();
        $open = self::open_snapshots();
        $snap = self::snapshot($order);
        $known = false;
        foreach ($open as $row) {
            if ((int) $row['id'] === (int) $snap['id']) {
                $known = true;
            }
        }
        if (!$known) {
            $open[] = $snap;
        }
        $changed = false;
        foreach ($rows as $index => $deposit) {
            if (!is_array($deposit) || (isset($deposit['state']) ? $deposit['state'] : '') !== 'open') {
                continue;
            }
            $match = viracard_match_deposit($deposit, $open, time());
            if ($match['status'] !== 'matched' || empty($match['order'])) {
                continue;
            }
            if (!viracard_inbox_can_bind($deposit, $match['order'])) {
                continue;
            }
            $target = ((int) $match['order']['id'] === (int) $order->get_id())
                ? $order
                : wc_get_order($match['order']['id']);
            if (!$target) {
                continue;
            }
            self::finish_match($target, $deposit);
            $rows[$index]['state'] = 'applied';
            $rows[$index]['order_id'] = (int) $target->get_id();
            $changed = true;
            break;
        }
        if ($changed) {
            self::save_inbox($rows);
        }
    }

    private static function store_row(array $deposit, $state, $order_id) {
        $rows = self::inbox();
        $deposit['state'] = $state;
        $deposit['order_id'] = (int) $order_id;
        $deposit['received_at'] = isset($deposit['received_at']) ? (int) $deposit['received_at'] : time();
        $rows[] = $deposit;
        self::save_inbox($rows);
    }

    public static function finish_match($order, array $deposit) {
        if ($order->is_paid()) {
            return;
        }
        $order->update_meta_data('_viracard_sms_id', isset($deposit['sms_id']) ? (string) $deposit['sms_id'] : '');
        $order->update_meta_data('_viracard_sms_tracking', isset($deposit['tracking']) ? (string) $deposit['tracking'] : '');
        $order->update_meta_data('_viracard_payer_last4', isset($deposit['payer_last4']) ? viracard_digits($deposit['payer_last4']) : '');
        $safe = $deposit;
        unset($safe['body']);
        $order->update_meta_data('_viracard_deposit', wp_json_encode($safe));
        $settings = ViraCard_Plugin::settings();
        if ($settings['auto_approve'] === 'yes') {
            $sms = isset($deposit['sms_id']) ? (string) $deposit['sms_id'] : '';
            $order->update_meta_data('_viracard_state', 'paid');
            $order->set_transaction_id($sms !== '' ? 'virapay-' . $sms : 'virapay');
            $order->save();
            $order->payment_complete($order->get_transaction_id());
            $order->add_order_note('ویراکارت: ویراپِی واریز را با مبلغ و بازهٔ زمانی جور کرد.');
            ViraCard_Notify::send($order, 'paid');
            return;
        }
        $order->update_meta_data('_viracard_state', 'review');
        $order->save();
        $order->add_order_note('ویراکارت: واریز جور شد. تأیید خودکار خاموش است و سفارش منتظر بررسی است.');
        ViraCard_Notify::send($order, 'review');
    }

    public static function approve($order) {
        if ($order->is_paid()) {
            return;
        }
        $order->update_meta_data('_viracard_state', 'paid');
        $order->save();
        $order->payment_complete('viracard-manual-' . $order->get_id());
        $order->add_order_note('ویراکارت: فروشنده پرداخت را تأیید کرد.');
        ViraCard_Notify::send($order, 'paid');
        ViraCard_Log::add('approve', 'paid', 'تأیید دستی', $order->get_id(), (string) $order->get_meta('_viracard_sms_id'));
    }

    public static function reject($order) {
        $order->update_meta_data('_viracard_state', 'rejected');
        $order->save();
        $order->update_status('failed', 'ویراکارت: پرداخت رد شد.');
        ViraCard_Notify::send($order, 'rejected');
        ViraCard_Log::add('reject', 'rejected', 'رد دستی', $order->get_id(), '');
    }

    public static function expire() {
        if (!function_exists('wc_get_orders')) {
            return;
        }
        $list = wc_get_orders(array(
            'status' => array('on-hold'),
            'payment_method' => 'viracard',
            'limit' => 80,
            'return' => 'objects',
        ));
        if (!is_array($list)) {
            return;
        }
        $now = time();
        foreach ($list as $order) {
            self::maybe_expire($order, $now);
        }
    }

    public static function maybe_expire($order, $now = null) {
        if (!is_a($order, 'WC_Order')) {
            return;
        }
        $now = $now === null ? time() : (int) $now;
        $state = (string) $order->get_meta('_viracard_state');
        if ($state !== 'awaiting') {
            return;
        }
        $expires = (int) $order->get_meta('_viracard_expires');
        if ($expires <= 0 || $expires > $now) {
            return;
        }
        if ($order->get_meta('_viracard_receipt') || $order->get_meta('_viracard_tracking')) {
            $order->update_meta_data('_viracard_state', 'review');
            $order->save();
            $order->add_order_note('ویراکارت: مهلت واریز تمام شد و اطلاعات مشتری برای بررسی مانده است.');
            ViraCard_Notify::send($order, 'review');
            ViraCard_Log::add('expire', 'review', 'مهلت تمام شد؛ رسید یا رهگیری دارد', $order->get_id(), '');
            return;
        }
        $order->update_meta_data('_viracard_state', 'expired');
        $order->save();
        $order->update_status('cancelled', 'ویراکارت: مهلت پرداخت تمام شد.');
        ViraCard_Notify::send($order, 'expired');
        ViraCard_Log::add('expire', 'expired', 'مهلت پرداخت تمام شد', $order->get_id(), '');
    }

    public static function post_proof() {
        $order = self::order_from_request('post');
        if (!$order) {
            status_header(403);
            exit;
        }
        if (!viracard_rate_ok('proof-' . $order->get_id(), 8, 600)) {
            self::flash($order, 'error', 'تعداد تلاش زیاد است. کمی بعد دوباره ثبت کنید.');
            self::redirect_pay($order);
        }
        $token = isset($_POST['form_token']) ? sanitize_text_field(wp_unslash($_POST['form_token'])) : '';
        $expect = (string) $order->get_meta('_viracard_form');
        if ($expect === '' || !hash_equals($expect, $token)) {
            self::flash($order, 'error', 'نشست فرم معتبر نیست. صفحه را یک بار تازه کنید.');
            self::redirect_pay($order);
        }
        $state = (string) $order->get_meta('_viracard_state');
        if (in_array($state, array('paid', 'rejected', 'expired'), true)) {
            self::redirect_pay($order);
        }
        $settings = ViraCard_Plugin::settings();
        if ($settings['tracking_mode'] !== 'off') {
            $tracking = viracard_ref(isset($_POST['tracking']) ? wp_unslash($_POST['tracking']) : '');
            if ($settings['tracking_mode'] === 'required' && $tracking === '') {
                self::flash($order, 'error', 'شماره رهگیری را وارد کنید.');
                self::redirect_pay($order);
            }
            if ($tracking !== '') {
                $order->update_meta_data('_viracard_tracking', $tracking);
            }
        }
        if ($settings['receipt_mode'] !== 'off' && !empty($_FILES['receipt']['name'])) {
            $saved = self::store_receipt($order, $_FILES['receipt']);
            if (is_wp_error($saved)) {
                $order->save();
                self::flash($order, 'error', $saved->get_error_message());
                self::redirect_pay($order);
            }
        } elseif ($settings['receipt_mode'] === 'required' && !$order->get_meta('_viracard_receipt')) {
            self::flash($order, 'error', 'تصویر رسید را بارگذاری کنید.');
            self::redirect_pay($order);
        }
        if ($settings['auto_approve'] !== 'yes' && ($order->get_meta('_viracard_receipt') || $order->get_meta('_viracard_tracking'))) {
            $order->update_meta_data('_viracard_state', 'review');
            $order->add_order_note('ویراکارت: مشتری اطلاعات پرداخت را فرستاد.');
            ViraCard_Notify::send($order, 'review');
        } else {
            $order->add_order_note('ویراکارت: مشتری اطلاعات پرداخت را فرستاد.');
        }
        $order->save();
        self::try_for_order($order);
        ViraCard_Log::add('proof', 'ok', 'اطلاعات مشتری ثبت شد', $order->get_id(), (string) $order->get_meta('_viracard_sms_id'));
        self::flash($order, 'ok', 'اطلاعات پرداخت ثبت شد.');
        self::redirect_pay($order);
    }

    public static function post_pick() {
        $order = self::order_from_request('post');
        if (!$order) {
            status_header(403);
            exit;
        }
        $token = isset($_POST['form_token']) ? sanitize_text_field(wp_unslash($_POST['form_token'])) : '';
        $expect = (string) $order->get_meta('_viracard_form');
        if ($expect === '' || !hash_equals($expect, $token)) {
            self::flash($order, 'error', 'نشست فرم معتبر نیست.');
            self::redirect_pay($order);
        }
        $card_id = isset($_POST['card_id']) ? sanitize_text_field(wp_unslash($_POST['card_id'])) : '';
        $settings = ViraCard_Plugin::settings();
        foreach (viracard_enabled_cards($settings) as $card) {
            if ($card['id'] !== $card_id) {
                continue;
            }
            $order->update_meta_data('_viracard_card_id', $card['id']);
            $order->update_meta_data('_viracard_card_last4', substr($card['number'], -4));
            $order->save();
            self::try_for_order($order);
            self::redirect_pay($order);
        }
        self::flash($order, 'error', 'این کارت در دسترس نیست.');
        self::redirect_pay($order);
    }

    public static function store_receipt($order, array $file) {
        if (!isset($file['error']) || (int) $file['error'] !== UPLOAD_ERR_OK) {
            return new WP_Error('viracard_file', 'بارگذاری رسید ناموفق بود.');
        }
        if (!isset($file['size']) || (int) $file['size'] <= 0 || (int) $file['size'] > 4 * 1024 * 1024) {
            return new WP_Error('viracard_file', 'حجم رسید باید کمتر از ۴ مگابایت باشد.');
        }
        if (!isset($file['tmp_name']) || !is_uploaded_file($file['tmp_name'])) {
            return new WP_Error('viracard_file', 'پروندهٔ رسید معتبر نیست.');
        }
        $info = @getimagesize($file['tmp_name']);
        $types = array(
            IMAGETYPE_JPEG => 'jpg',
            IMAGETYPE_PNG => 'png',
            IMAGETYPE_GIF => 'gif',
        );
        if (defined('IMAGETYPE_WEBP')) {
            $types[IMAGETYPE_WEBP] = 'webp';
        }
        $kind = is_array($info) && isset($info[2]) ? $info[2] : null;
        if (!isset($types[$kind])) {
            return new WP_Error('viracard_file', 'رسید باید تصویر JPG یا PNG یا WEBP یا GIF باشد.');
        }
        $upload = wp_upload_dir();
        if (!empty($upload['error'])) {
            return new WP_Error('viracard_file', 'پوشهٔ بارگذاری در دسترس نیست.');
        }
        $dir = trailingslashit($upload['basedir']) . 'viracard-private/' . (int) $order->get_id();
        if (!wp_mkdir_p($dir)) {
            return new WP_Error('viracard_file', 'پوشهٔ رسید ساخته نشد.');
        }
        if (!file_exists($dir . '/index.php')) {
            file_put_contents($dir . '/index.php', "<?php\n// Silence.\n");
        }
        $ht = trailingslashit($upload['basedir']) . 'viracard-private/.htaccess';
        if (!file_exists($ht)) {
            file_put_contents($ht, "Require all denied\nDeny from all\n");
        }
        $name = bin2hex(random_bytes(12)) . '.' . $types[$kind];
        $dest = $dir . '/' . $name;
        if (!move_uploaded_file($file['tmp_name'], $dest)) {
            return new WP_Error('viracard_file', 'ذخیرهٔ رسید ناموفق بود.');
        }
        $order->update_meta_data('_viracard_receipt', (int) $order->get_id() . '/' . $name);
        return $dest;
    }

    public static function serve_receipt() {
        if (!current_user_can('manage_woocommerce')) {
            status_header(403);
            exit;
        }
        $order_id = isset($_GET['order_id']) ? absint($_GET['order_id']) : 0;
        check_admin_referer('viracard_receipt_' . $order_id);
        $order = wc_get_order($order_id);
        $rel = $order ? (string) $order->get_meta('_viracard_receipt') : '';
        if (!$order || !preg_match('#^(\d+)/([a-f0-9]{24}\.(jpg|png|webp|gif))$#', $rel, $m)) {
            status_header(404);
            exit;
        }
        if ((int) $m[1] !== $order_id) {
            status_header(404);
            exit;
        }
        $upload = wp_upload_dir();
        $path = trailingslashit($upload['basedir']) . 'viracard-private/' . $rel;
        $real = realpath($path);
        $root = realpath(trailingslashit($upload['basedir']) . 'viracard-private');
        if (!$real || !$root || strpos($real, $root . DIRECTORY_SEPARATOR) !== 0 || !is_file($real)) {
            status_header(404);
            exit;
        }
        $mime = array('jpg' => 'image/jpeg', 'png' => 'image/png', 'webp' => 'image/webp', 'gif' => 'image/gif');
        header('Content-Type: ' . $mime[$m[3]]);
        header('X-Content-Type-Options: nosniff');
        header('Content-Length: ' . filesize($real));
        readfile($real);
        exit;
    }

    public static function gated_order($source) {
        return self::order_from_request($source);
    }

    public static function order_from_request($source) {
        $bag = $source === 'post' ? $_POST : $_GET;
        $id = isset($bag['order_id']) ? absint($bag['order_id']) : 0;
        if ($id === 0 && $source !== 'post' && isset($_GET['viracard_pay'])) {
            $id = absint($_GET['viracard_pay']);
        }
        $key = isset($bag['key']) ? wc_clean(wp_unslash($bag['key'])) : '';
        if ($key === '' && isset($bag['order_key'])) {
            $key = wc_clean(wp_unslash($bag['order_key']));
        }
        $order = $id ? wc_get_order($id) : false;
        if (!$order || !is_string($key) || $key === '' || !hash_equals($order->get_order_key(), $key)) {
            return null;
        }
        if ($order->get_payment_method() !== 'viracard') {
            return null;
        }
        return $order;
    }

    public static function flash($order, $type, $text) {
        set_transient('viracard_flash_' . (int) $order->get_id(), array('type' => $type, 'text' => $text), 90);
    }

    public static function take_flash($order) {
        $key = 'viracard_flash_' . (int) $order->get_id();
        $flash = get_transient($key);
        delete_transient($key);
        return is_array($flash) ? $flash : array();
    }

    public static function redirect_pay($order) {
        wp_safe_redirect(self::pay_url($order));
        exit;
    }
}

function viracard_rate_ok($bucket, $limit, $window) {
    $key = 'viracard_rl_' . md5((string) $bucket);
    $hit = get_transient($key);
    $now = time();
    if (!is_array($hit) || $now - (int) $hit['t'] >= (int) $window) {
        $hit = array('n' => 0, 't' => $now);
    }
    $hit['n']++;
    set_transient($key, $hit, (int) $window);
    return (int) $hit['n'] <= (int) $limit;
}

function viracard_remote_ip() {
    $ip = isset($_SERVER['REMOTE_ADDR']) ? (string) $_SERVER['REMOTE_ADDR'] : '';
    return preg_match('/^[0-9a-fA-F:.]+$/', $ip) ? $ip : '0';
}

function viracard_enabled_cards(array $settings) {
    $out = array();
    $cards = isset($settings['cards']) && is_array($settings['cards']) ? $settings['cards'] : array();
    foreach ($cards as $card) {
        if (!is_array($card) || (isset($card['enabled']) && $card['enabled'] !== 'yes')) {
            continue;
        }
        $number = viracard_digits(isset($card['number']) ? $card['number'] : '');
        if (!viracard_luhn($number)) {
            continue;
        }
        $card['number'] = $number;
        $out[] = $card;
    }
    return $out;
}
