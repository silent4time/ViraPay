<?php
if (!defined('ABSPATH')) {
    exit;
}

class ViraCard_Notify {
    public static function send($order, $kind) {
        if (!is_a($order, 'WC_Order') || !function_exists('wp_mail')) {
            return;
        }
        $settings = ViraCard_Plugin::settings();
        $number = $order->get_order_number();
        $texts = array(
            'paid' => array(
                'پرداخت سفارش ' . $number . ' تأیید شد',
                'واریز کارت‌به‌کارت این سفارش تأیید شد.',
            ),
            'review' => array(
                'سفارش ' . $number . ' منتظر بررسی است',
                'اطلاعات پرداخت کارت‌به‌کارت ثبت شد و منتظر بررسی است.',
            ),
            'rejected' => array(
                'پرداخت سفارش ' . $number . ' رد شد',
                'پرداخت کارت‌به‌کارت این سفارش تأیید نشد.',
            ),
            'expired' => array(
                'مهلت سفارش ' . $number . ' تمام شد',
                'مهلت واریز تمام شد و سفارش لغو گردید.',
            ),
        );
        if (!isset($texts[$kind])) {
            return;
        }
        $subject = $texts[$kind][0];
        $html = self::html($texts[$kind][1], $number, $order->get_formatted_order_total());
        $headers = array('Content-Type: text/html; charset=UTF-8');
        if ($settings['notify_customer'] === 'yes') {
            $email = $order->get_billing_email();
            if (is_string($email) && $email !== '') {
                wp_mail($email, $subject, $html, $headers);
            }
        }
        if ($settings['notify_admin'] === 'yes') {
            $admin = get_option('admin_email');
            if (is_string($admin) && $admin !== '') {
                wp_mail($admin, $subject, $html, $headers);
            }
        }
    }

    private static function html($lead, $number, $total) {
        $lead = viracard_h($lead);
        $number = viracard_h($number);
        $total = wp_strip_all_tags((string) $total);
        $total = viracard_h($total);
        return '<div dir="rtl" lang="fa" style="font-family:Vazirmatn,Tahoma,sans-serif;background:#F4F4F4;padding:24px;color:#0D0D0D">'
            . '<div style="max-width:520px;margin:0 auto;background:#fff;border-radius:16px;padding:24px">'
            . '<p style="margin:0 0 8px;color:#6E6E6E">ویراکارت</p>'
            . '<h1 style="margin:0 0 12px;font-size:22px">سفارش ' . $number . '</h1>'
            . '<p style="margin:0 0 8px;font-size:16px;line-height:1.8">' . $lead . '</p>'
            . '<p style="margin:0;color:#6E6E6E">مبلغ سفارش: ' . $total . '</p>'
            . '</div></div>';
    }
}
