<?php
if (!defined('ABSPATH')) {
    exit;
}

class ViraCard_Settings {
    public static function menu() {
        add_submenu_page(
            'woocommerce',
            'ویراکارت',
            'ویراکارت',
            'manage_woocommerce',
            'viracard',
            array(__CLASS__, 'render')
        );
    }

    public static function assets($hook) {
        $screen = function_exists('get_current_screen') ? get_current_screen() : null;
        $id = $screen ? $screen->id : '';
        $load = $hook === 'woocommerce_page_viracard' || $id === 'shop_order' || $id === 'woocommerce_page_wc-orders';
        if (!$load) {
            return;
        }
        $base = plugins_url('assets/', VIRACARD_FILE);
        wp_enqueue_style('viracard-fonts', $base . 'css/fonts.css', array(), VIRACARD_VERSION);
        wp_enqueue_style('viracard-ui', $base . 'css/ui.css', array('viracard-fonts'), VIRACARD_VERSION);
        wp_enqueue_style('viracard-admin', $base . 'css/admin.css', array('viracard-ui'), VIRACARD_VERSION);
        if ($hook === 'woocommerce_page_viracard') {
            wp_enqueue_script('viracard-admin', $base . 'js/admin.js', array(), VIRACARD_VERSION, true);
        }
    }

    public static function render() {
        if (!current_user_can('manage_woocommerce')) {
            return;
        }
        $settings = ViraCard_Plugin::settings();
        $notice = get_transient('viracard_admin_' . get_current_user_id());
        if (is_array($notice)) {
            delete_transient('viracard_admin_' . get_current_user_id());
        } else {
            $notice = array();
        }
        if ($_SERVER['REQUEST_METHOD'] === 'POST') {
            check_admin_referer('viracard_save');
            $saved = self::sanitize($_POST, $settings);
            if (is_wp_error($saved)) {
                $draft = $saved->get_error_data();
                if (is_array($draft)) {
                    $settings = array_merge($settings, $draft);
                }
                $notice = array('type' => 'error', 'text' => $saved->get_error_message());
            } else {
                update_option('viracard_settings', $saved, false);
                $text = 'تنظیمات ذخیره شد.';
                if (!empty($_POST['do_test'])) {
                    $probe = ViraCard_Webhook::probe();
                    $text = $probe['message'];
                    $notice = array('type' => $probe['ok'] ? 'ok' : 'error', 'text' => $text);
                } else {
                    $notice = array('type' => 'ok', 'text' => $text);
                }
                set_transient('viracard_admin_' . get_current_user_id(), $notice, 60);
                wp_safe_redirect(admin_url('admin.php?page=viracard'));
                exit;
            }
        }
        $ping = get_option('viracard_last_ping', array());
        $ping_label = 'هنوز پینگی از گوشی نرسیده است.';
        $fresh = false;
        if (is_array($ping) && !empty($ping['t'])) {
            $fresh = time() - (int) $ping['t'] < 600;
            $when = function_exists('wp_date') ? wp_date('Y/m/d H:i', (int) $ping['t']) : date('Y/m/d H:i', (int) $ping['t']);
            $store = isset($ping['store']) && $ping['store'] !== '' ? $ping['store'] : 'ویترین';
            $ping_label = 'آخرین پینگ ' . $store . ' در ' . $when;
        }
        $events = array();
        foreach (ViraCard_Log::recent(20) as $row) {
            $events[] = array(
                'time' => function_exists('wp_date') ? wp_date('m/d H:i', (int) $row['t']) : date('m/d H:i', (int) $row['t']),
                'event' => $row['event'],
                'result' => $row['result'],
                'order_id' => $row['order_id'],
                'detail' => $row['detail'],
            );
        }
        echo viracard_admin_markup(array(
            'settings' => $settings,
            'banks' => viracard_banks(),
            'form_action' => admin_url('admin.php?page=viracard'),
            'nonce' => wp_create_nonce('viracard_save'),
            'notice' => isset($notice['text']) ? $notice['text'] : '',
            'notice_type' => isset($notice['type']) ? $notice['type'] : '',
            'webhook_url' => rest_url('viracard/v1/hook'),
            'check_url' => ViraCard_Updater::check_url(),
            'ping_label' => $ping_label,
            'ping_fresh' => $fresh,
            'events' => $events,
        ));
    }

    public static function sanitize($input, array $prev) {
        $errors = array();
        $next = $prev;
        $next['enabled'] = !empty($input['enabled']) ? 'yes' : 'no';
        $next['auto_approve'] = !empty($input['auto_approve']) ? 'yes' : 'no';
        $next['unique_amount'] = !empty($input['unique_amount']) ? 'yes' : 'no';
        $direction = isset($input['unique_direction']) ? $input['unique_direction'] : (isset($prev['unique_direction']) ? $prev['unique_direction'] : 'add');
        $next['unique_direction'] = $direction === 'subtract' ? 'subtract' : 'add';
        $next['notify_customer'] = !empty($input['notify_customer']) ? 'yes' : 'no';
        $next['notify_admin'] = !empty($input['notify_admin']) ? 'yes' : 'no';
        $next['title'] = sanitize_text_field(isset($input['title']) ? $input['title'] : $prev['title']);
        $next['description'] = sanitize_text_field(isset($input['description']) ? $input['description'] : '');
        $next['instructions'] = sanitize_textarea_field(isset($input['instructions']) ? $input['instructions'] : '');
        if ($next['title'] === '') {
            $errors[] = 'عنوان درگاه خالی است.';
        }
        $unit = isset($input['amount_unit']) ? $input['amount_unit'] : 'toman';
        $next['amount_unit'] = $unit === 'rial' ? 'rial' : 'toman';
        $strategy = isset($input['card_strategy']) ? $input['card_strategy'] : 'rotate';
        $next['card_strategy'] = in_array($strategy, array('rotate', 'random', 'fixed', 'choose'), true) ? $strategy : 'rotate';
        foreach (array('unique_min', 'unique_max') as $key) {
            $next[$key] = isset($input[$key]) ? (int) $input[$key] : (int) $prev[$key];
        }
        if ($next['unique_min'] < 1 || $next['unique_max'] > 50000 || $next['unique_min'] > $next['unique_max']) {
            $errors[] = 'بازهٔ دنبالهٔ مبلغ درست نیست.';
        }
        foreach (array('time_window' => 'پنجرهٔ تطبیق', 'order_timeout' => 'مهلت سفارش') as $key => $label) {
            $next[$key] = isset($input[$key]) ? (int) $input[$key] : (int) $prev[$key];
            if ($next[$key] < 5 || $next[$key] > 180) {
                $errors[] = $label . ' باید بین ۵ و ۱۸۰ دقیقه باشد.';
            }
        }
        foreach (array('receipt_mode', 'tracking_mode') as $key) {
            $mode = isset($input[$key]) ? $input[$key] : 'off';
            $next[$key] = in_array($mode, array('off', 'optional', 'required'), true) ? $mode : 'off';
        }
        $token = isset($input['api_token']) ? trim((string) wp_unslash($input['api_token'])) : '';
        if ($token === '') {
            $next['api_token'] = (string) $prev['api_token'];
        } elseif (strlen($token) < 16 || preg_match('/\s/', $token)) {
            $errors[] = 'توکن باید دست‌کم ۱۶ نویسه و بدون فاصله باشد.';
            $next['api_token'] = (string) $prev['api_token'];
        } else {
            $next['api_token'] = $token;
        }
        $software = isset($input['software_token']) ? trim((string) wp_unslash($input['software_token'])) : '';
        if ($software === '') {
            $next['software_token'] = isset($prev['software_token']) ? (string) $prev['software_token'] : '';
        } elseif (strlen($software) < 16 || preg_match('/\s/', $software)) {
            $errors[] = 'توکن نرم‌افزار باید دست‌کم ۱۶ نویسه و بدون فاصله باشد.';
            $next['software_token'] = isset($prev['software_token']) ? (string) $prev['software_token'] : '';
        } else {
            $next['software_token'] = $software;
        }
        if (!empty($input['clear_update_key'])) {
            $next['update_key'] = '';
        } else {
            $key = isset($input['update_key']) ? trim((string) wp_unslash($input['update_key'])) : '';
            if ($key === '') {
                $next['update_key'] = (string) $prev['update_key'];
            } elseif (preg_match('/^cuk_[a-f0-9]{12}_[a-f0-9]{40}$/', $key)) {
                $next['update_key'] = $key;
            } else {
                $errors[] = 'شکل کلید به‌روزرسانی درست نیست.';
                $next['update_key'] = (string) $prev['update_key'];
            }
        }
        $cards = array();
        $seen = array();
        $rows = isset($input['cards']) && is_array($input['cards']) ? $input['cards'] : array();
        if (count($rows) > 12) {
            $errors[] = 'بیش از ۱۲ کارت پذیرفته نمی‌شود.';
            $rows = array_slice($rows, 0, 12);
        }
        foreach ($rows as $row) {
            if (!is_array($row)) {
                continue;
            }
            $number = viracard_digits(isset($row['number']) ? wp_unslash($row['number']) : '');
            $holder = sanitize_text_field(isset($row['holder']) ? wp_unslash($row['holder']) : '');
            $iban = strtoupper(preg_replace('/\s+/', '', viracard_fa_to_en(isset($row['iban']) ? wp_unslash($row['iban']) : '')));
            if ($number === '' && $holder === '' && $iban === '') {
                continue;
            }
            if (!viracard_luhn($number)) {
                $errors[] = 'شماره کارت «' . $holder . '» ۱۶ رقم معتبر نیست.';
            }
            if ($holder === '') {
                $errors[] = 'نام دارندهٔ کارت خالی است.';
            }
            if (!viracard_valid_sheba($iban)) {
                $errors[] = 'شبای «' . $holder . '» درست نیست.';
            }
            if ($number !== '' && isset($seen[$number])) {
                $errors[] = 'شماره کارت تکراری است.';
            }
            $seen[$number] = true;
            $bank = isset($row['bank']) ? sanitize_key($row['bank']) : 'other';
            if (!isset(viracard_banks()[$bank])) {
                $bank = 'other';
            }
            $id = isset($row['id']) ? sanitize_key($row['id']) : '';
            if (!preg_match('/^c[a-f0-9]{8}$/', $id)) {
                $id = 'c' . bin2hex(random_bytes(4));
            }
            $cards[] = array(
                'id' => $id,
                'number' => $number,
                'holder' => $holder,
                'bank' => $bank,
                'iban' => $iban,
                'enabled' => !empty($row['enabled']) ? 'yes' : 'no',
            );
        }
        $next['cards'] = $cards;
        $fixed = isset($input['fixed_card']) ? sanitize_key($input['fixed_card']) : '';
        $next['fixed_card'] = '';
        foreach ($cards as $card) {
            if ($card['id'] === $fixed) {
                $next['fixed_card'] = $fixed;
            }
        }
        if ($errors) {
            return new WP_Error('viracard_settings', implode(' ', $errors), $next);
        }
        return $next;
    }
}
