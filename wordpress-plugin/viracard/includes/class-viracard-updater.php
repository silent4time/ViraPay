<?php
/**
 * به‌روزرسانی ویراکارت از سرور کاریونیت. نسخه از سربرگ فایل افزونه خوانده می‌شود.
 */
if (!defined('ABSPATH')) {
    exit;
}

class ViraCard_Updater {
    public static function init() {
        if (!class_exists('Carunit_Update_Client', false)) {
            require_once __DIR__ . '/class-carunit-update-client.php';
        }
        $file = dirname(__DIR__) . '/viracard.php';
        $config = Carunit_Update_Client::resolve('viracard', array(
            'kind' => 'plugin',
            'file' => $file,
            'version' => VIRACARD_VERSION,
            'name' => 'ویراکارت',
            'description' => 'درگاه کارت‌به‌کارت ووکامرس با تأیید خودکار ویراپِی.',
        ));
        if (trim((string) $config['key']) === '') {
            $opt = get_option('viracard_settings', array());
            if (is_array($opt) && !empty($opt['update_key'])) {
                $config['key'] = (string) $opt['update_key'];
            }
        }
        $client = new Carunit_Update_Client($config);
        $client->boot();
        return $client;
    }

    public static function check_url() {
        $flag = 'cu_chk_' . substr(md5('viracard'), 0, 8);
        return wp_nonce_url(add_query_arg($flag, '1', self_admin_url('plugins.php')), $flag);
    }
}
