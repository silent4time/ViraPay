<?php
if (!defined('ABSPATH')) {
    exit;
}

class ViraCard_Log {
    const OPTION = 'viracard_events';

    public static function add($event, $result, $detail, $order_id = 0, $sms_id = '') {
        $rows = get_option(self::OPTION, array());
        if (!is_array($rows)) {
            $rows = array();
        }
        $text = (string) $detail;
        if (function_exists('mb_substr')) {
            $text = mb_substr($text, 0, 240);
        } else {
            $text = substr($text, 0, 240);
        }
        $rows[] = array(
            't' => time(),
            'event' => (string) $event,
            'result' => (string) $result,
            'detail' => $text,
            'order_id' => (int) $order_id,
            'sms_id' => (string) $sms_id,
        );
        if (count($rows) > 200) {
            $rows = array_slice($rows, -200);
        }
        update_option(self::OPTION, $rows, false);
    }

    public static function recent($limit = 30) {
        $rows = get_option(self::OPTION, array());
        if (!is_array($rows)) {
            return array();
        }
        return array_slice(array_reverse($rows), 0, (int) $limit);
    }
}
