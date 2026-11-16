<?php
if (!defined('ABSPATH')) {
    exit;
}

class ViraCard_Gateway extends WC_Payment_Gateway {
    public function __construct() {
        $this->id = 'viracard';
        $this->method_title = 'ویراکارت';
        $this->method_description = 'کارت‌به‌کارت با تأیید خودکار ویراپِی.';
        $this->has_fields = false;
        $this->supports = array('products');
        $this->init_form_fields();
        $this->init_settings();
        $settings = ViraCard_Plugin::settings();
        $this->enabled = $settings['enabled'] === 'yes' ? 'yes' : 'no';
        $this->title = $settings['title'];
        $this->description = $settings['description'];
    }

    public function init_form_fields() {
        $this->form_fields = array(
            'hint' => array(
                'title' => 'تنظیمات',
                'type' => 'title',
                'description' => 'کارت‌ها، توکن و قواعد تطبیق در صفحهٔ ویراکارت تنظیم می‌شوند.',
            ),
        );
    }

    public function admin_options() {
        $url = admin_url('admin.php?page=viracard');
        echo '<h2>ویراکارت</h2>';
        echo '<p>تنظیمات این درگاه در صفحهٔ اختصاصی ویراکارت است.</p>';
        echo '<p><a class="button button-primary" href="' . esc_url($url) . '">باز کردن تنظیمات ویراکارت</a></p>';
    }

    public function is_available() {
        if ($this->enabled !== 'yes') {
            return false;
        }
        if (!viracard_enabled_cards(ViraCard_Plugin::settings())) {
            return false;
        }
        return parent::is_available();
    }

    public function process_payment($order_id) {
        $order = wc_get_order($order_id);
        $ready = ViraCard_Orders::prepare($order);
        if (is_wp_error($ready)) {
            wc_add_notice($ready->get_error_message(), 'error');
            return array('result' => 'failure');
        }
        return array(
            'result' => 'success',
            'redirect' => ViraCard_Orders::pay_url($order),
        );
    }
}
