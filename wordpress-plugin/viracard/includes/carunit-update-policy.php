<?php
/**
 * قواعد مشترک کلاینت، بدون وردپرس و بدون توکن.
 * نشانی گیت‌هاب پذیرفته نمی‌شود و چک‌سام ناقص یا ناهماهنگ رد می‌شود.
 */
if (!function_exists('carunit_update_leak')) {
    function carunit_update_leak($text) {
        $t = strtolower((string) $text);
        foreach (array('api.github.com', 'githubusercontent.com', 'github_pat_', 'objects.githubusercontent.com') as $needle) {
            if (strpos($t, $needle) !== false) return true;
        }
        return false;
    }
}

if (!function_exists('carunit_update_parse')) {
    function carunit_update_parse($url, $fn) {
        if ($fn === 'wp_parse_url' && function_exists('wp_parse_url')) return wp_parse_url($url);
        return parse_url((string) $url);
    }
}

if (!function_exists('carunit_update_safe_base')) {
    function carunit_update_safe_base($url, $fn = 'parse_url', $allow_http = false) {
        $url = trim((string) $url);
        if ($url === '' || preg_match('/[\x00-\x20]/', $url) || carunit_update_leak($url)) return '';
        $p = carunit_update_parse($url, $fn);
        if (!is_array($p) || empty($p['scheme']) || empty($p['host']) || !empty($p['user']) || !empty($p['pass'])) return '';
        $scheme = strtolower($p['scheme']);
        $host = strtolower($p['host']);
        if (strpos($host, 'github') !== false) return '';
        $local = ($host === 'localhost' || $host === '127.0.0.1');
        if ($scheme !== 'https' && !($scheme === 'http' && ($local || $allow_http))) return '';
        $port = isset($p['port']) ? ':' . (int) $p['port'] : '';
        $path = isset($p['path']) ? rtrim((string) $p['path'], '/') : '';
        if (strpos($path, '..') !== false) return '';
        return $scheme . '://' . $host . $port . $path;
    }
}

if (!function_exists('carunit_update_package_safe')) {
    function carunit_update_package_safe($package, $server, $fn = 'parse_url') {
        if ($server === '' || carunit_update_leak($package)) return false;
        $p = carunit_update_parse($package, $fn);
        $s = carunit_update_parse($server, $fn);
        if (!is_array($p) || !is_array($s) || empty($p['host']) || empty($s['host'])) return false;
        if (strtolower((string) $p['scheme']) !== strtolower((string) $s['scheme'])) return false;
        if (strtolower((string) $p['host']) !== strtolower((string) $s['host'])) return false;
        $pp = isset($p['port']) ? (int) $p['port'] : 0;
        $sp = isset($s['port']) ? (int) $s['port'] : 0;
        if ($pp !== $sp) return false;
        $base = isset($s['path']) ? rtrim((string) $s['path'], '/') : '';
        $path = isset($p['path']) ? (string) $p['path'] : '';
        $prefix = $base . '/wp-json/carunit-update/v1/';
        return strpos($path, $prefix) === 0;
    }
}

if (!function_exists('carunit_update_verify_hash')) {
    function carunit_update_verify_hash($path, $expected) {
        $expected = strtolower((string) $expected);
        if (!preg_match('/^[a-f0-9]{64}$/', $expected) || !is_file($path)) {
            return 'چک‌سام بسته موجود یا قابل تأیید نیست.';
        }
        $have = hash_file('sha256', $path);
        if (!is_string($have) || strlen($have) !== 64 || !hash_equals($expected, $have)) {
            return 'چک‌سام بسته با مقدار اعلام‌شده یکسان نیست.';
        }
        return true;
    }
}

if (!function_exists('carunit_update_origin')) {
    function carunit_update_origin($url, $fn = 'parse_url') {
        $base = carunit_update_safe_base($url, $fn, true);
        if ($base === '') return '';
        $p = carunit_update_parse($base, $fn);
        if (!is_array($p) || empty($p['host'])) return '';
        $host = strtolower($p['host']);
        $host = preg_replace('/^www\./', '', $host);
        $port = isset($p['port']) ? (int) $p['port'] : 0;
        $path = isset($p['path']) ? trim((string) $p['path'], '/') : '';
        if (strpos($path, '..') !== false) return '';
        return $host . ':' . $port . '/' . $path;
    }
}

if (!function_exists('carunit_update_same_install')) {
    function carunit_update_same_install($left, $right, $fn = 'parse_url') {
        $a = carunit_update_origin($left, $fn);
        $b = carunit_update_origin($right, $fn);
        if ($a === '' || $b === '' || strlen($a) !== strlen($b)) return false;
        return hash_equals($a, $b);
    }
}

if (!function_exists('carunit_update_is_newer')) {
    function carunit_update_is_newer($remote, $current) {
        if (!preg_match('/^\d+(\.\d+){0,3}$/', (string) $remote)) return false;
        if (!preg_match('/^\d+(\.\d+){0,3}$/', (string) $current)) return true;
        return version_compare((string) $remote, (string) $current, '>');
    }
}

if (!function_exists('carunit_update_lines')) {
    function carunit_update_lines($text) {
        $text = (string) $text;
        $lines = preg_split('/\R/u', $text);
        if (!is_array($lines)) $lines = preg_split("/\r\n|\n|\r/", $text);
        return is_array($lines) ? $lines : array($text);
    }
}

if (!function_exists('carunit_update_published_version')) {
    /** null یعنی نسخهٔ منتشرشده‌ای نیست. false یعنی مقدار نامعتبر است. */
    function carunit_update_published_version($value) {
        if ($value === null || $value === '') return null;
        if (!is_string($value) || !preg_match('/^\d+(\.\d+){0,3}$/', $value)) return false;
        return $value;
    }
}
