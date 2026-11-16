<?php
if (!defined('ABSPATH')) {
    exit;
}

class ViraCard_Admin_Order {
    public static function render($order) {
        if (!is_a($order, 'WC_Order') || $order->get_payment_method() !== 'viracard') {
            return;
        }
        if (!current_user_can('manage_woocommerce')) {
            return;
        }
        $settings = ViraCard_Plugin::settings();
        $unit = (string) $order->get_meta('_viracard_unit');
        if ($unit !== 'rial' && $unit !== 'toman') {
            $unit = $settings['amount_unit'];
        }
        $money = viracard_money_parts((int) $order->get_meta('_viracard_expected_rial'), $unit);
        $card_text = 'هنوز انتخاب نشده';
        $card_id = (string) $order->get_meta('_viracard_card_id');
        foreach ($settings['cards'] as $card) {
            if (is_array($card) && isset($card['id']) && $card['id'] === $card_id) {
                $card_text = viracard_mask_card($card['number']) . ' — ' . $card['holder'];
            }
        }
        $state = (string) $order->get_meta('_viracard_state');
        $expires = (int) $order->get_meta('_viracard_expires');
        $receipt = (string) $order->get_meta('_viracard_receipt');
        echo viracard_order_panel(array(
            'state_label' => viracard_state_label($state),
            'amount' => $money['primary'] . ' ' . $money['unit'],
            'card' => $card_text,
            'tracking' => (string) $order->get_meta('_viracard_tracking'),
            'sms_tracking' => (string) $order->get_meta('_viracard_sms_tracking'),
            'expires' => $expires ? (function_exists('wp_date') ? wp_date('Y/m/d H:i', $expires) : date('Y/m/d H:i', $expires)) : '—',
            'receipt_url' => $receipt ? wp_nonce_url(admin_url('admin-post.php?action=viracard_receipt&order_id=' . $order->get_id()), 'viracard_receipt_' . $order->get_id()) : '',
            'can_decide' => !$order->is_paid() && $state !== 'rejected' && $state !== 'expired',
            'decide_action' => admin_url('admin-post.php'),
            'order_id' => $order->get_id(),
            'nonce' => wp_create_nonce('viracard_decide_' . $order->get_id()),
        ));
    }

    public static function post_decide() {
        if (!current_user_can('manage_woocommerce')) {
            wp_die('اجازهٔ این کار را ندارید.');
        }
        $order_id = isset($_POST['order_id']) ? absint($_POST['order_id']) : 0;
        check_admin_referer('viracard_decide_' . $order_id);
        $order = wc_get_order($order_id);
        if (!$order || $order->get_payment_method() !== 'viracard') {
            wp_die('سفارش ویراکارت پیدا نشد.');
        }
        $decision = isset($_POST['decision']) ? sanitize_key(wp_unslash($_POST['decision'])) : '';
        if ($decision === 'approve') {
            ViraCard_Orders::approve($order);
        } elseif ($decision === 'reject') {
            ViraCard_Orders::reject($order);
        }
        wp_safe_redirect($order->get_edit_order_url());
        exit;
    }
}
