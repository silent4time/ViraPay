<?php
if (!defined('ABSPATH')) {
    exit;
}

class ViraCard_Plugin {
    public static function defaults() {
        return array(
            'enabled' => 'yes',
            'title' => 'کارت به کارت',
            'description' => 'پرداخت کارت‌به‌کارت. مبلغ دقیق و کارت مقصد بعد از ثبت سفارش نشان داده می‌شود.',
            'instructions' => 'مبلغ را دقیق و به همان کارت واریز کنید. اگر چند سفارش هم‌زمان باشد، دنبالهٔ مبلغ آن‌ها را از هم جدا می‌کند.',
            'amount_unit' => 'toman',
            'card_strategy' => 'rotate',
            'fixed_card' => '',
            'cards' => array(),
            'api_token' => '',
            'software_token' => '',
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
    }

    public static function settings() {
        $saved = get_option('viracard_settings', array());
        if (!is_array($saved)) {
            $saved = array();
        }
        $settings = array_merge(self::defaults(), $saved);
        if (!isset($settings['cards']) || !is_array($settings['cards'])) {
            $settings['cards'] = array();
        }
        return $settings;
    }

    public static function boot() {
        add_filter('woocommerce_payment_gateways', function ($methods) {
            $methods[] = 'ViraCard_Gateway';
            return $methods;
        });
        add_action('rest_api_init', array('ViraCard_Webhook', 'register'));
        add_action('admin_menu', array('ViraCard_Settings', 'menu'));
        add_action('admin_enqueue_scripts', array('ViraCard_Settings', 'assets'));
        add_action('admin_post_viracard_proof', array('ViraCard_Orders', 'post_proof'));
        add_action('admin_post_nopriv_viracard_proof', array('ViraCard_Orders', 'post_proof'));
        add_action('admin_post_viracard_pick_card', array('ViraCard_Orders', 'post_pick'));
        add_action('admin_post_nopriv_viracard_pick_card', array('ViraCard_Orders', 'post_pick'));
        add_action('admin_post_viracard_decide', array('ViraCard_Admin_Order', 'post_decide'));
        add_action('admin_post_viracard_receipt', array('ViraCard_Orders', 'serve_receipt'));
        add_action('template_redirect', array('ViraCard_Payment', 'maybe_render'));
        add_action('viracard_expire_orders', array('ViraCard_Orders', 'expire'));
        add_action('woocommerce_admin_order_data_after_order_details', array('ViraCard_Admin_Order', 'render'));
        add_filter('plugin_action_links_' . plugin_basename(VIRACARD_FILE), array(__CLASS__, 'links'));
    }

    public static function links($links) {
        $url = admin_url('admin.php?page=viracard');
        array_unshift($links, '<a href="' . esc_url($url) . '">تنظیمات</a>');
        return $links;
    }

    public static function activate() {
        if (!wp_next_scheduled('viracard_expire_orders')) {
            wp_schedule_event(time() + 60, 'viracard_five_minutes', 'viracard_expire_orders');
        }
    }

    public static function deactivate() {
        wp_clear_scheduled_hook('viracard_expire_orders');
    }
}
