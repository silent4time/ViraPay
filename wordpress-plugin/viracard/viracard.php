<?php
/**
 * Plugin Name: ویراکارت
 * Plugin URI: https://carunit.ir/
 * Description: درگاه کارت‌به‌کارت ووکامرس با تأیید خودکار ویراپِی.
 * Version: 1.1.0
 * Author: کاریونیت
 * Author URI: https://carunit.ir/
 * Text Domain: viracard
 * Requires at least: 6.5
 * Requires PHP: 7.4
 * Requires Plugins: woocommerce
 * WC requires at least: 8.2
 * WC tested up to: 9.4
 */

if (!defined('ABSPATH')) {
    exit;
}

define('VIRACARD_FILE', __FILE__);
define('VIRACARD_DIR', plugin_dir_path(__FILE__));

function viracard_version() {
    if (!function_exists('get_file_data')) {
        return '1.0.0';
    }
    $data = get_file_data(VIRACARD_FILE, array('Version' => 'Version'));
    $version = isset($data['Version']) ? trim((string) $data['Version']) : '';
    return $version !== '' ? $version : '1.0.0';
}

define('VIRACARD_VERSION', viracard_version());

require_once VIRACARD_DIR . 'includes/viracard-protocol.php';
require_once VIRACARD_DIR . 'includes/viracard-match.php';
require_once VIRACARD_DIR . 'includes/viracard-banks.php';
require_once VIRACARD_DIR . 'includes/viracard-views.php';
require_once VIRACARD_DIR . 'includes/class-viracard-log.php';
require_once VIRACARD_DIR . 'includes/class-viracard-updater.php';
require_once VIRACARD_DIR . 'includes/class-viracard-plugin.php';
require_once VIRACARD_DIR . 'includes/class-viracard-notify.php';
require_once VIRACARD_DIR . 'includes/class-viracard-orders.php';
require_once VIRACARD_DIR . 'includes/class-viracard-webhook.php';
require_once VIRACARD_DIR . 'includes/class-viracard-payment.php';
require_once VIRACARD_DIR . 'includes/class-viracard-settings.php';
require_once VIRACARD_DIR . 'includes/class-viracard-admin-order.php';
require_once VIRACARD_DIR . 'includes/class-viracard-blocks-support.php';

add_action('before_woocommerce_init', function () {
    if (class_exists(\Automattic\WooCommerce\Utilities\FeaturesUtil::class)) {
        \Automattic\WooCommerce\Utilities\FeaturesUtil::declare_compatibility('custom_order_tables', VIRACARD_FILE, true);
        \Automattic\WooCommerce\Utilities\FeaturesUtil::declare_compatibility('cart_checkout_blocks', VIRACARD_FILE, true);
    }
});

add_filter('cron_schedules', function ($schedules) {
    $schedules['viracard_five_minutes'] = array(
        'interval' => 300,
        'display' => 'هر پنج دقیقه (ویراکارت)',
    );
    return $schedules;
});

add_action('plugins_loaded', function () {
    ViraCard_Updater::init();
    if (class_exists('WC_Payment_Gateway')) {
        require_once VIRACARD_DIR . 'includes/class-viracard-gateway.php';
        ViraCard_Plugin::boot();
        return;
    }
    add_action('admin_notices', function () {
        if (!current_user_can('activate_plugins')) {
            return;
        }
        echo '<div class="notice notice-warning" dir="rtl" lang="fa"><p>ویراکارت برای کار کردن به ووکامرس نیاز دارد.</p></div>';
    });
}, 20);

register_activation_hook(VIRACARD_FILE, array('ViraCard_Plugin', 'activate'));
register_deactivation_hook(VIRACARD_FILE, array('ViraCard_Plugin', 'deactivate'));
