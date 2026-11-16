<?php
if (!defined('ABSPATH')) {
    exit;
}

add_action('woocommerce_blocks_loaded', function () {
    $parent = 'Automattic\\WooCommerce\\Blocks\\Payments\\Integrations\\AbstractPaymentMethodType';
    if (!class_exists($parent)) {
        return;
    }
    require_once __DIR__ . '/class-viracard-blocks.php';
    add_action('woocommerce_blocks_payment_method_type_registration', function ($registry) {
        if (class_exists('ViraCard_Blocks', false)) {
            $registry->register(new ViraCard_Blocks());
        }
    });
});
