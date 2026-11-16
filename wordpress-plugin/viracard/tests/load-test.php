<?php
function add_action() {}
function add_filter() {}
function register_activation_hook() {}
function register_deactivation_hook() {}
function plugin_dir_path($file) { return dirname($file) . '/'; }
function plugin_basename($file) { return 'viracard/viracard.php'; }

define('ABSPATH', __DIR__ . '/');
require dirname(__DIR__) . '/viracard.php';

class WC_Payment_Gateway {
    public $enabled = 'no';
    public function init_form_fields() {}
    public function init_settings() {}
    public function is_available() { return $this->enabled === 'yes'; }
}
function get_option($name, $default = false) { return $default; }

require dirname(__DIR__) . '/includes/class-viracard-gateway.php';
$gateway = new ViraCard_Gateway();
if ($gateway->id !== 'viracard') {
    fwrite(STDERR, "gateway id missing\n");
    exit(1);
}
echo "loaded\n";
