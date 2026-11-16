<?php
/**
 * کلاینت مشترک به‌روزرسانی کاریونیت.
 * این فایل توکن گیت‌هاب نمی‌خواند و نشانی گیت‌هاب را دنبال نمی‌کند.
 * کپی یکسان در هر محصولی که از همین کلاینت استفاده می‌کند نگه داشته می‌شود.
 */
if (!defined('ABSPATH')) exit;

require_once __DIR__ . '/carunit-update-policy.php';

class Carunit_Update_Client {

    const LIB = '2';

    protected $args;
    protected static $checking = array();

    public function __construct(array $args) {
        $this->args = $args;
    }

    public static function resolve($slug, array $defaults) {
        $server = defined('CARUNIT_UPDATE_SERVER') ? (string) CARUNIT_UPDATE_SERVER : 'https://carunit.ir';
        $key = defined('CARUNIT_UPDATE_KEY') ? (string) CARUNIT_UPDATE_KEY : '';
        $site = function_exists('home_url') ? home_url('/') : '';
        if ($key === '' && function_exists('carunit_update_server_credential')) {
            $cred = carunit_update_server_credential($slug);
            if (is_array($cred) && !empty($cred['key'])) {
                $key = (string) $cred['key'];
                if (!empty($cred['server'])) $server = (string) $cred['server'];
                if (!empty($cred['site'])) $site = (string) $cred['site'];
            }
        }
        return array_merge($defaults, array(
            'slug' => $slug,
            'server' => $server,
            'key' => $key,
            'site' => $site,
        ));
    }

    public function boot() {
        if ($this->kind() === 'archive') return;
        $update = $this->kind() === 'theme' ? 'update_themes' : 'update_plugins';
        add_filter('pre_set_site_transient_' . $update, array($this, 'inject'), 10, 1);
        add_filter('site_transient_' . $update, array($this, 'scrub'), 10, 1);
        add_filter('upgrader_pre_download', array($this, 'pre_download'), 9, 4);
        add_filter('upgrader_source_selection', array($this, 'fix_source'), 10, 4);
        add_action('upgrader_process_complete', array($this, 'purge'), 10, 2);
        if ($this->kind() === 'plugin') {
            add_filter('plugins_api', array($this, 'plugins_api'), 20, 3);
            add_filter('plugin_row_meta', array($this, 'row_meta'), 20, 2);
            add_action('admin_init', array($this, 'handle_check_now'), 0);
            add_action('admin_notices', array($this, 'admin_notice'));
        } else {
            add_filter('theme_action_links', array($this, 'theme_links'), 10, 2);
            add_action('admin_init', array($this, 'handle_check_now'), 0);
            add_action('admin_notices', array($this, 'admin_notice'));
        }
        delete_site_transient('cu_theme_update_info');
        delete_site_transient('ctb_update_info');
    }

    public function check($force = false) {
        $this->ensure_key();
        $this->sync_installed_version();
        $slug = (string) $this->arg('slug');
        if ($slug !== '' && isset(self::$checking[$slug])) return array('state' => 'error');
        $key = trim((string) $this->arg('key'));
        if ($key === '' || CUS_self_key_invalid($key)) return array('state' => 'nokey');
        if (!$this->can_local()) {
            $base = self::safe_server_base((string) $this->arg('server'));
            if ($base === '') return array('state' => 'error');
        }
        $cache = $this->cache_key();
        if (!$force) {
            $saved = get_site_transient($cache);
            if (is_array($saved) && isset($saved['state'])) return $saved;
            if (self::$checking) return array('state' => 'error');
        }
        self::$checking[$slug] = 1;
        $result = $this->remote_check();
        unset(self::$checking[$slug]);
        $ttl = self::OK_cache($result) ? 6 * HOUR_IN_SECONDS : self::error_ttl($result);
        if ($result['state'] !== 'forbidden') {
            set_site_transient($cache, $result, $ttl);
        } else {
            set_site_transient($cache, $result, 5 * MINUTE_IN_SECONDS);
        }
        return $result;
    }

    protected function installed_version() {
        $file = (string) $this->arg('file');
        if ($this->kind() === 'plugin' && $file !== '' && function_exists('get_file_data')) {
            $data = get_file_data($file, array('Version' => 'Version'));
            if (!empty($data['Version'])) return trim((string) $data['Version']);
        }
        if ($this->kind() === 'theme' && function_exists('wp_get_theme')) {
            $theme = wp_get_theme($this->stylesheet());
            if ($theme && $theme->exists()) {
                $v = $theme->get('Version');
                if (is_string($v) && $v !== '') return trim($v);
            }
        }
        return trim((string) $this->arg('version'));
    }

    protected function sync_installed_version() {
        $installed = $this->installed_version();
        if ($installed !== '') $this->args['version'] = $installed;
    }

    protected function ensure_key() {
        $key = trim((string) $this->arg('key'));
        if ($key !== '' && !CUS_self_key_invalid($key)) return;
        if (!function_exists('carunit_update_server_credential')) return;
        $cred = carunit_update_server_credential((string) $this->arg('slug'));
        if (!is_array($cred) || empty($cred['key'])) return;
        $this->args['key'] = (string) $cred['key'];
        if (!empty($cred['server'])) $this->args['server'] = (string) $cred['server'];
        if (!empty($cred['site'])) $this->args['site'] = (string) $cred['site'];
    }

    public function download_to($dest) {
        $dest = (string) $dest;
        $base = basename($dest);
        if ($base === '' || $base === '.' || $base === '..' || strpos($dest, "\0") !== false) {
            return new WP_Error('carunit_update_checksum', 'مسیر ذخیره نامعتبر است.');
        }
        $dir = dirname($dest);
        if (!is_dir($dir) || !is_writable($dir)) return new WP_Error('carunit_update_checksum', 'پوشهٔ ذخیره قابل نوشتن نیست.');
        $info = $this->check(true);
        if (!is_array($info) || $info['state'] !== 'ok' || empty($info['sha256'])) {
            return new WP_Error('carunit_update_checksum', 'چک‌سام قابل تأیید نیست.');
        }
        $part = $dest . '.part-' . bin2hex(random_bytes(4));
        $got = $this->fetch_verified($info, $part);
        if (is_wp_error($got)) {
            @unlink($part);
            return $got;
        }
        if (!@rename($part, $dest)) {
            @unlink($part);
            return new WP_Error('carunit_update_checksum', 'ذخیرهٔ بسته ناموفق بود.');
        }
        return $dest;
    }

    public function inject($transient) {
        if (!is_object($transient) || self::$checking) return $transient;
        $remote = $this->check(false);
        $key = $this->item_key();
        $version = ($remote['state'] === 'ok' && !empty($remote['version'])) ? $remote['version'] : $this->arg('version');
        $package = $this->stable_package_url();
        if ($this->kind() === 'theme') {
            $item = array(
                'theme' => $key,
                'new_version' => $version,
                'url' => 'https://carunit.ir/',
                'package' => $package,
                'requires' => isset($remote['requires']) ? $remote['requires'] : '6.5',
                'requires_php' => isset($remote['requires_php']) ? $remote['requires_php'] : '7.4',
            );
        } else {
            $item = (object) array(
                'id' => 'carunit.ir/' . $this->arg('slug'),
                'slug' => $this->arg('slug'),
                'plugin' => $key,
                'new_version' => $version,
                'url' => 'https://carunit.ir/',
                'package' => $package,
                'tested' => isset($remote['tested']) ? $remote['tested'] : '',
                'requires' => isset($remote['requires']) ? $remote['requires'] : '6.5',
                'requires_php' => isset($remote['requires_php']) ? $remote['requires_php'] : '7.4',
            );
        }
        $installed = $this->installed_version();
        $newer = $remote['state'] === 'ok' && !empty($remote['version']) && $package !== '' && self::is_newer((string) $remote['version'], $installed);
        if ($newer) {
            $transient->response[$key] = $item;
            unset($transient->no_update[$key]);
        } elseif ($remote['state'] === 'ok') {
            $transient->no_update[$key] = $item;
            unset($transient->response[$key]);
        }
        return $transient;
    }

    public function scrub($transient) {
        if (!is_object($transient)) return $transient;
        $key = $this->item_key();
        $installed = $this->installed_version();
        if (!empty($transient->response[$key])) {
            $row = $transient->response[$key];
            $new = is_object($row) ? (string) (isset($row->new_version) ? $row->new_version : '') : (string) (isset($row['new_version']) ? $row['new_version'] : '');
            if ($new !== '' && !self::is_newer($new, $installed)) {
                $transient->no_update[$key] = $row;
                unset($transient->response[$key]);
            }
        }
        foreach (array('response', 'no_update') as $bucket) {
            if (empty($transient->{$bucket}[$key])) continue;
            $item = $transient->{$bucket}[$key];
            $pkg = is_object($item) ? (string) (isset($item->package) ? $item->package : '') : (string) (isset($item['package']) ? $item['package'] : '');
            if (self::forbidden_leak($pkg) || !self::package_url_is_safe($pkg, $this->server_base())) {
                unset($transient->{$bucket}[$key]);
            }
        }
        return $transient;
    }

    public function pre_download($reply, $package, $upgrader, $hook_extra = array()) {
        if ($reply !== false && !is_wp_error($reply)) return $reply;
        if (!$this->is_our_job($hook_extra)) return $reply;
        $server = $this->server_base();
        if (!self::package_url_is_safe((string) $package, $server)) {
            return new WP_Error('carunit_update_package', 'نشانی بسته نامعتبر است.');
        }
        if (self::forbidden_leak($package)) return new WP_Error('carunit_update_package', 'نشانی بسته نامعتبر است.');
        $info = $this->check(true);
        if (!is_array($info) || $info['state'] !== 'ok' || empty($info['sha256'])) {
            return new WP_Error('carunit_update_checksum', 'چک‌سام قابل تأیید نیست.');
        }
        if (!function_exists('wp_tempnam')) require_once ABSPATH . 'wp-admin/includes/file.php';
        $tmp = wp_tempnam($this->arg('slug'));
        if (!$tmp) return new WP_Error('carunit_update_checksum', 'پروندهٔ موقت ساخته نشد.');
        $got = $this->fetch_verified($info, $tmp);
        if (is_wp_error($got)) {
            @unlink($tmp);
            return $got;
        }
        return $tmp;
    }

    public function fix_source($source, $remote_source, $upgrader, $hook_extra = array()) {
        global $wp_filesystem;
        if (is_wp_error($source) || !$wp_filesystem) return $source;
        if (!$this->is_our_job($hook_extra)) return $source;
        $folder = $this->kind() === 'theme' ? $this->stylesheet() : dirname($this->plugin_basename());
        if (!preg_match('/^[A-Za-z0-9_-]{1,80}$/', (string) $folder)) {
            return new WP_Error('carunit_update_folder', 'پوشهٔ مقصد نامعتبر است.');
        }
        $mark = $this->kind() === 'theme' ? 'style.css' : basename((string) $this->arg('file'));
        $src = trailingslashit($source);
        if (!$wp_filesystem->exists($src . $mark)) {
            return new WP_Error('carunit_update_folder', 'ساختار بسته شناخته نشد.');
        }
        $desired = trailingslashit($remote_source) . $folder . '/';
        if (untrailingslashit($src) === untrailingslashit($desired)) return $desired;
        if ($wp_filesystem->move(untrailingslashit($src), untrailingslashit($desired), true)) return $desired;
        return new WP_Error('carunit_update_folder', 'تغییر نام پوشهٔ بسته ممکن نشد.');
    }

    public function purge($upgrader = null, $options = array()) {
        $type = $this->kind() === 'theme' ? 'theme' : 'plugin';
        if (($options['type'] ?? '') === $type) delete_site_transient($this->cache_key());
    }

    public function plugins_api($result, $action, $args) {
        if ($action !== 'plugin_information' || (isset($args->slug) ? $args->slug : '') !== $this->arg('slug')) return $result;
        $info = $this->check(false);
        $version = ($info['state'] === 'ok' && !empty($info['version'])) ? $info['version'] : $this->arg('version');
        return (object) array(
            'name' => $this->arg('name'),
            'slug' => $this->arg('slug'),
            'version' => $version,
            'author' => '<a href="https://carunit.ir">کاریونیت</a>',
            'homepage' => 'https://carunit.ir/',
            'download_link' => $this->stable_package_url(),
            'requires' => isset($info['requires']) ? $info['requires'] : '6.5',
            'requires_php' => isset($info['requires_php']) ? $info['requires_php'] : '7.4',
            'tested' => isset($info['tested']) ? $info['tested'] : '',
            'last_updated' => isset($info['published']) ? $info['published'] : '',
            'sections' => array(
                'description' => '<div dir="rtl" style="text-align:right;font-family:Vazirmatn,Tahoma,sans-serif">' . esc_html((string) $this->arg('description')) . '</div>',
                'changelog' => self::changelog_html(isset($info['changelog']) ? $info['changelog'] : ''),
            ),
        );
    }

    public function admin_notice() {
        $cap = $this->kind() === 'theme' ? 'update_themes' : 'update_plugins';
        if (!current_user_can($cap)) return;
        $screen = function_exists('get_current_screen') ? get_current_screen() : null;
        $id = $screen ? $screen->id : '';
        $pages = $this->kind() === 'theme' ? array('dashboard', 'themes', 'update-core') : array('dashboard', 'plugins', 'update-core');
        $this->ensure_key();
        $info = get_site_transient($this->cache_key());
        if (!empty($_GET[$this->checked_flag()])) {
            $click = get_site_transient('cu_click_' . substr(md5((string) $this->arg('slug')), 0, 12));
            if (is_array($click)) $info = $click;
        }
        $style = 'direction:rtl;text-align:right;font-family:Vazirmatn,Tahoma,sans-serif';
        $installed = $this->installed_version();
        if (is_array($info) && $info['state'] === 'ok' && !empty($info['update']) && self::is_newer((string) $info['version'], $installed) && in_array($id, $pages, true)) {
            echo '<div class="notice notice-warning" style="' . esc_attr($style) . '"><p>'
                . esc_html(sprintf('نسخهٔ جدید %1$s (%2$s) آماده است. نسخهٔ فعلی: %3$s.', $this->arg('name'), $info['version'], $installed))
                . ' <a class="button button-primary" href="' . esc_url($this->update_url()) . '">به‌روزرسانی</a>'
                . ' <a href="' . esc_url($this->check_url()) . '">بررسی دوباره</a></p></div>';
        } elseif (!empty($_GET[$this->checked_flag()])) {
            $msg = (is_array($info) && $info['state'] === 'ok' && empty($info['update'])) ? ($this->arg('name') . ' به‌روز است.') : 'بررسی به‌روزرسانی کامل نشد. بعداً دوباره تلاش کنید.';
            if (is_array($info) && $info['state'] === 'nokey') $msg = 'کلید به‌روزرسانی تنظیم نشده است.';
            echo '<div class="notice notice-info is-dismissible" style="' . esc_attr($style) . '"><p>' . esc_html($msg) . '</p></div>';
        }
    }

    public function handle_check_now() {
        if (empty($_GET[$this->check_flag()])) return;
        $cap = $this->kind() === 'theme' ? 'update_themes' : 'update_plugins';
        if (!current_user_can($cap)) return;
        check_admin_referer($this->check_flag());
        $this->ensure_key();
        delete_site_transient($this->cache_key());
        $result = $this->check(true);
        set_site_transient('cu_click_' . substr(md5((string) $this->arg('slug')), 0, 12), $result, 10 * MINUTE_IN_SECONDS);
        delete_site_transient($this->kind() === 'theme' ? 'update_themes' : 'update_plugins');
        if ($this->kind() === 'theme') wp_update_themes();
        else wp_update_plugins();
        $target = $this->kind() === 'theme' ? 'themes.php' : 'plugins.php';
        wp_safe_redirect(add_query_arg($this->checked_flag(), '1', self_admin_url($target)));
        exit;
    }

    public function row_meta($meta, $file) {
        if ($file !== $this->plugin_basename() || !current_user_can('update_plugins')) return $meta;
        $meta[] = '<a href="' . esc_url($this->check_url()) . '">بررسی به‌روزرسانی</a>';
        return $meta;
    }

    public function theme_links($actions, $theme) {
        if (is_object($theme) && $theme->get_stylesheet() === $this->stylesheet() && current_user_can('update_themes')) {
            $actions['carunit_check'] = '<a href="' . esc_url($this->check_url()) . '">بررسی به‌روزرسانی</a>';
        }
        return $actions;
    }

    public static function changelog_html($md) {
        $html = '';
        $open = false;
        foreach (carunit_update_lines($md) as $line) {
            $line = trim($line);
            if ($line === '' || self::forbidden_leak($line)) continue;
            if (preg_match('/^#{1,6}\s*(.+)$/u', $line, $m)) {
                if ($open) { $html .= '</ul>'; $open = false; }
                $html .= '<h4>' . esc_html($m[1]) . '</h4>';
            } elseif (preg_match('/^[\-\*]\s+(.+)$/u', $line, $m)) {
                if (!$open) { $html .= '<ul>'; $open = true; }
                $html .= '<li>' . esc_html($m[1]) . '</li>';
            } else {
                $html .= '<p>' . esc_html($line) . '</p>';
            }
        }
        if ($open) $html .= '</ul>';
        return '<div dir="rtl" style="text-align:right;font-family:Vazirmatn,Tahoma,sans-serif">' . $html . '</div>';
    }

    public static function safe_server_base($url) {
        return carunit_update_safe_base($url, 'wp_parse_url');
    }

    public static function package_url_is_safe($package, $server) {
        return carunit_update_package_safe($package, $server, 'wp_parse_url');
    }

    public static function verify_hash($path, $expected) {
        $ok = carunit_update_verify_hash($path, $expected);
        if ($ok === true) return true;
        return new WP_Error('carunit_update_checksum', $ok);
    }

    public static function is_newer($remote, $current) {
        return carunit_update_is_newer($remote, $current);
    }

    public static function forbidden_leak($text) {
        return carunit_update_leak($text);
    }

    protected function remote_check() {
        if ($this->can_local()) {
            $res = carunit_update_server_dispatch('check', $this->request_args());
            return $this->normalize(is_array($res) ? $res : array(), true);
        }
        $url = self::safe_server_base((string) $this->arg('server'));
        if ($url === '') return array('state' => 'error');
        $endpoint = $url . '/wp-json/carunit-update/v1/products/' . rawurlencode($this->arg('slug'));
        $res = wp_remote_get($endpoint, array(
            'timeout' => 20,
            'redirection' => 0,
            'limit_response_size' => 262144,
            'headers' => array(
                'Authorization' => 'Bearer ' . trim((string) $this->arg('key')),
                'X-Carunit-Site' => (string) $this->arg('site'),
                'X-Carunit-Version' => (string) $this->arg('version'),
                'Accept' => 'application/json',
                'User-Agent' => 'CarunitUpdateClient/' . $this->arg('version') . '; ' . $this->arg('slug'),
            ),
        ));
        if (is_wp_error($res)) return array('state' => 'error');
        $code = (int) wp_remote_retrieve_response_code($res);
        if ($code >= 300 && $code < 400) return array('state' => 'error');
        $body = (string) wp_remote_retrieve_body($res);
        if (self::forbidden_leak($body)) return array('state' => 'error');
        $json = json_decode($body, true);
        if (!is_array($json)) return array('state' => 'error');
        $json['status'] = $code;
        return $this->normalize($json, false);
    }

    protected function normalize(array $json, $local) {
        if (self::forbidden_leak(wp_json_encode($json))) return array('state' => 'error');
        $status = isset($json['status']) ? (int) $json['status'] : 200;
        if ($status === 403 || (isset($json['error']) && $json['error'] === 'forbidden')) return array('state' => 'forbidden');
        if ($status === 429 || (isset($json['error']) && $json['error'] === 'rate_limited')) return array('state' => 'error');
        if ($status === 503 || empty($json['ok'])) return array('state' => 'error');
        $server = $this->server_base();
        $package = (array_key_exists('package', $json) && $json['package'] !== null) ? (string) $json['package'] : '';
        if ($package !== '' && !self::package_url_is_safe($package, $server)) return array('state' => 'error');
        $version = carunit_update_published_version(array_key_exists('version', $json) ? $json['version'] : null);
        if ($version === false) return array('state' => 'error');
        $sha_raw = array_key_exists('sha256', $json) ? $json['sha256'] : null;
        $sha = ($sha_raw === null || $sha_raw === '') ? '' : strtolower((string) $sha_raw);
        if ($sha !== '' && !preg_match('/^[a-f0-9]{64}$/', $sha)) return array('state' => 'error');
        if ($version !== null && $sha === '') return array('state' => 'error');
        return array(
            'state' => 'ok',
            'version' => $version === null ? '' : $version,
            'update' => $version !== null && !empty($json['update']),
            'sha256' => $sha,
            'checksum_required' => !empty($json['checksum_required']),
            'changelog' => isset($json['changelog']) ? (string) $json['changelog'] : '',
            'published' => isset($json['published']) ? (string) $json['published'] : '',
            'package' => $package,
            'package_name' => isset($json['package_name']) ? (string) $json['package_name'] : '',
            'requires' => isset($json['requires']) ? (string) $json['requires'] : '',
            'requires_php' => isset($json['requires_php']) ? (string) $json['requires_php'] : '',
            'tested' => isset($json['tested']) ? (string) $json['tested'] : '',
            'name' => isset($json['name']) ? (string) $json['name'] : '',
            'local' => $local ? 1 : 0,
        );
    }

    protected function fetch_verified(array $info, $dest) {
        if ($this->can_local() && function_exists('carunit_update_server_dispatch')) {
            $copy = carunit_update_server_dispatch('materialize', $this->request_args());
            if (!is_array($copy) || empty($copy['ok']) || empty($copy['path'])) {
                return new WP_Error('carunit_update_checksum', 'دریافت بسته ممکن نشد.');
            }
            if (!@copy($copy['path'], $dest)) {
                @unlink($copy['path']);
                return new WP_Error('carunit_update_checksum', 'دریافت بسته ممکن نشد.');
            }
            @unlink($copy['path']);
            return self::verify_hash($dest, $info['sha256']);
        }
        $package = isset($info['package']) ? (string) $info['package'] : '';
        $server = self::safe_server_base((string) $this->arg('server'));
        if (!self::package_url_is_safe($package, $server) || strpos($package, '/download') === false) {
            return new WP_Error('carunit_update_package', 'نشانی بسته نامعتبر است.');
        }
        $res = wp_remote_get($package, array(
            'timeout' => 120,
            'redirection' => 0,
            'stream' => true,
            'filename' => $dest,
            'limit_response_size' => 64 * 1024 * 1024,
            'headers' => array(
                'Accept' => 'application/octet-stream',
                'User-Agent' => 'CarunitUpdateClient/' . $this->arg('version'),
            ),
        ));
        if (is_wp_error($res)) return new WP_Error('carunit_update_checksum', 'دریافت بسته ممکن نشد.');
        $code = (int) wp_remote_retrieve_response_code($res);
        if ($code !== 200) {
            @unlink($dest);
            return new WP_Error('carunit_update_checksum', 'دریافت بسته ممکن نشد.');
        }
        $loc = wp_remote_retrieve_header($res, 'location');
        if (is_string($loc) && $loc !== '') {
            @unlink($dest);
            return new WP_Error('carunit_update_package', 'نشانی بسته نامعتبر است.');
        }
        return self::verify_hash($dest, $info['sha256']);
    }

    protected function can_local() {
        if (!function_exists('carunit_update_server_dispatch') || !function_exists('home_url')) return false;
        return carunit_update_same_install(home_url('/'), (string) $this->arg('server'), 'wp_parse_url');
    }

    protected function request_args() {
        return array(
            'slug' => $this->arg('slug'),
            'key' => $this->arg('key'),
            'site' => $this->arg('site'),
            'version' => $this->arg('version'),
        );
    }

    protected function server_base() {
        $base = self::safe_server_base((string) $this->arg('server'));
        if ($base === '' && $this->can_local()) {
            $base = carunit_update_safe_base((string) $this->arg('server'), 'wp_parse_url', true);
        }
        return $base;
    }

    protected function stable_package_url() {
        $base = $this->server_base();
        if ($base === '') return '';
        return $base . '/wp-json/carunit-update/v1/products/' . rawurlencode($this->arg('slug')) . '/package';
    }

    protected function is_our_job($hook) {
        if (!is_array($hook)) $hook = array();
        if ($this->kind() === 'theme') return (isset($hook['theme']) ? $hook['theme'] : '') === $this->stylesheet();
        return (isset($hook['plugin']) ? $hook['plugin'] : '') === $this->plugin_basename();
    }

    protected function kind() {
        $k = (string) $this->arg('kind');
        return in_array($k, array('plugin', 'theme', 'archive'), true) ? $k : 'archive';
    }

    protected function arg($name) {
        return isset($this->args[$name]) ? $this->args[$name] : '';
    }

    protected function stylesheet() {
        if ($this->arg('stylesheet')) return (string) $this->arg('stylesheet');
        return function_exists('get_stylesheet') ? get_stylesheet() : '';
    }

    protected function plugin_basename() {
        return function_exists('plugin_basename') ? plugin_basename((string) $this->arg('file')) : '';
    }

    protected function item_key() {
        return $this->kind() === 'theme' ? $this->stylesheet() : $this->plugin_basename();
    }

    protected function cache_key() {
        $this->ensure_key();
        return 'cu_upd_' . substr(md5($this->arg('slug') . '|' . $this->arg('server') . '|' . $this->arg('site')), 0, 20);
    }

    protected function check_flag() {
        return 'cu_chk_' . substr(md5($this->arg('slug')), 0, 8);
    }

    protected function checked_flag() {
        return $this->check_flag() . '_done';
    }

    protected function check_url() {
        $page = $this->kind() === 'theme' ? 'themes.php' : 'plugins.php';
        return wp_nonce_url(add_query_arg($this->check_flag(), '1', self_admin_url($page)), $this->check_flag());
    }

    protected function update_url() {
        if ($this->kind() === 'theme') {
            $theme = $this->stylesheet();
            return wp_nonce_url(self_admin_url('update.php?action=upgrade-theme&theme=' . rawurlencode($theme)), 'upgrade-theme_' . $theme);
        }
        $plugin = $this->plugin_basename();
        return wp_nonce_url(self_admin_url('update.php?action=upgrade-plugin&plugin=' . rawurlencode($plugin)), 'upgrade-plugin_' . $plugin);
    }

    protected static function OK_cache($result) {
        return is_array($result) && $result['state'] === 'ok';
    }

    protected static function error_ttl($result) {
        if (is_array($result) && $result['state'] === 'forbidden') return 5 * MINUTE_IN_SECONDS;
        if (is_array($result) && $result['state'] === 'nokey') return 5 * MINUTE_IN_SECONDS;
        return HOUR_IN_SECONDS;
    }
}

if (!function_exists('CUS_self_key_invalid')) {
    function CUS_self_key_invalid($key) {
        return !preg_match('/^cuk_[a-f0-9]{12}_[a-f0-9]{40}$/', (string) $key);
    }
}
