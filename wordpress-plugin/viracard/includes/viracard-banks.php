<?php
/**
 * Bank colors for the payment card. Names are Persian. Marks are color, not copied logos.
 */
if (!defined('ABSPATH')) {
    exit;
}

function viracard_banks() {
    return array(
        'mellat' => array('name' => 'بانک ملت', 'c1' => '#C4161C', 'c2' => '#6E0C10'),
        'melli' => array('name' => 'بانک ملی ایران', 'c1' => '#C8962E', 'c2' => '#1B3A6B'),
        'saderat' => array('name' => 'بانک صادرات', 'c1' => '#163A78', 'c2' => '#0C2348'),
        'tejarat' => array('name' => 'بانک تجارت', 'c1' => '#0E4D8B', 'c2' => '#082848'),
        'sepah' => array('name' => 'بانک سپه', 'c1' => '#0E6B3C', 'c2' => '#083820'),
        'pasargad' => array('name' => 'بانک پاسارگاد', 'c1' => '#F5C518', 'c2' => '#1A1A1A'),
        'parsian' => array('name' => 'بانک پارسیان', 'c1' => '#8C1D4A', 'c2' => '#3E0E22'),
        'resalat' => array('name' => 'بانک قرض‌الحسنه رسالت', 'c1' => '#0E7A4A', 'c2' => '#084028'),
        'maskan' => array('name' => 'بانک مسکن', 'c1' => '#E07A12', 'c2' => '#7A3E08'),
        'saman' => array('name' => 'بانک سامان', 'c1' => '#1494C8', 'c2' => '#0A3A52'),
        'ayandeh' => array('name' => 'بانک آینده', 'c1' => '#6B3A8C', 'c2' => '#2A1438'),
        'keshavarzi' => array('name' => 'بانک کشاورزی', 'c1' => '#1B7A32', 'c2' => '#0C3818'),
        'refah' => array('name' => 'بانک رفاه', 'c1' => '#0A6EBD', 'c2' => '#083058'),
        'shahr' => array('name' => 'بانک شهر', 'c1' => '#D0121A', 'c2' => '#4A1014'),
        'sina' => array('name' => 'بانک سینا', 'c1' => '#0A3D8C', 'c2' => '#061E48'),
        'dey' => array('name' => 'بانک دی', 'c1' => '#0C7A40', 'c2' => '#083820'),
        'gardeshgari' => array('name' => 'بانک گردشگری', 'c1' => '#0A7A3E', 'c2' => '#1A1A1A'),
        'karafarin' => array('name' => 'بانک کارآفرین', 'c1' => '#241A6E', 'c2' => '#100C30'),
        'eghtesad' => array('name' => 'بانک اقتصاد نوین', 'c1' => '#6A2C86', 'c2' => '#2A1038'),
        'post' => array('name' => 'پست بانک', 'c1' => '#C8102E', 'c2' => '#4A1018'),
        'iranzamin' => array('name' => 'بانک ایران زمین', 'c1' => '#C4A15A', 'c2' => '#3A2A10'),
        'mehr' => array('name' => 'بانک مهر ایران', 'c1' => '#0B6E4F', 'c2' => '#083828'),
        'taavon' => array('name' => 'بانک توسعه تعاون', 'c1' => '#1565C0', 'c2' => '#0A2A50'),
        'other' => array('name' => 'کارت بانکی', 'c1' => '#2C2C2C', 'c2' => '#0D0D0D'),
    );
}

function viracard_bank($id) {
    $banks = viracard_banks();
    if (isset($banks[$id])) {
        return $banks[$id];
    }
    return $banks['other'];
}
