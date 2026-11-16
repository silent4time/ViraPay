<?php
if (!defined('ABSPATH')) {
    exit;
}

class ViraCard_Blocks extends Automattic\WooCommerce\Blocks\Payments\Integrations\AbstractPaymentMethodType {
    protected $name = 'viracard';

    public function initialize() {
        $this->settings = ViraCard_Plugin::settings();
    }

    public function is_active() {
        return isset($this->settings['enabled'])
            && $this->settings['enabled'] === 'yes'
            && viracard_enabled_cards($this->settings);
    }

    public function get_payment_method_script_handles() {
        wp_register_script(
            'viracard-blocks',
            plugins_url('assets/js/blocks.js', VIRACARD_FILE),
            array('wc-blocks-registry', 'wc-settings', 'wp-element', 'wp-html-entities'),
            VIRACARD_VERSION,
            true
        );
        return array('viracard-blocks');
    }

    public function get_payment_method_data() {
        return array(
            'title' => isset($this->settings['title']) ? $this->settings['title'] : 'کارت به کارت',
            'description' => isset($this->settings['description']) ? $this->settings['description'] : '',
            'supports' => array('products'),
        );
    }
}
