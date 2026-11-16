<?php
if (!defined('WP_UNINSTALL_PLUGIN')) {
    exit;
}

delete_option('viracard_settings');
delete_option('viracard_events');
delete_option('viracard_deposits');
delete_option('viracard_seen_sms');
delete_option('viracard_rotate');
delete_option('viracard_last_ping');
wp_clear_scheduled_hook('viracard_expire_orders');
