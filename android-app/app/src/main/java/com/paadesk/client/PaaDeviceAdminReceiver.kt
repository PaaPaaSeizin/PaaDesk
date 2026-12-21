package com.paadesk.client

import android.app.admin.DeviceAdminReceiver

/**
 * 端末スリープ（DevicePolicyManager.lockNow）用のデバイス管理レシーバ。
 * 機能は「画面をロックして消灯する」だけなので中身は空でよい。
 * 有効化はアプリ設定画面のボタンから行う。
 */
class PaaDeviceAdminReceiver : DeviceAdminReceiver()
