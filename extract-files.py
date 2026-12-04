#!/usr/bin/env -S PYTHONPATH=../../../tools/extract-utils python3
#
# SPDX-FileCopyrightText: 2024 The LineageOS Project
# SPDX-License-Identifier: Apache-2.0
#

from audio_acdb_fixup import fixup_audio_acdb_loader
from camera_sat_fixup import fixup_sat_buffers
from camera_session_fixup import fixup_camera_session_streams
from mius_poll_fixup import fixup_mius_poll_timeout

from extract_utils.fixups_blob import (
    blob_fixup,
    blob_fixups_user_type,
)
from extract_utils.fixups_lib import (
    lib_fixups,
    lib_fixups_user_type,
)
from extract_utils.main import (
    ExtractUtils,
    ExtractUtilsModule,
)

blob_fixups: blob_fixups_user_type = {
    'system/framework/WfdCommon.jar': blob_fixup()
        .apktool_patch('blob-patches/WfdCommon.patch'),
    'system_ext/lib64/libwfdservice.so': blob_fixup()
        .replace_needed('android.media.audio.common.types-V4-cpp.so', 'android.media.audio.common.types-V5-cpp.so'),
    'vendor/etc/init/init.mi_thermald.rc': blob_fixup()
        .regex_replace('.*seclabel u:r:mi_thermald:s0\n', ''),
    'vendor/etc/seccomp_policy/atfwd@2.0.policy': blob_fixup()
        .add_line_if_missing('gettid: 1'),
    'vendor/etc/seccomp_policy/codec2.vendor.base-arm.policy': blob_fixup()
        .regex_replace(r'(?m)^futex: 1\n', '')
        .add_line_if_missing('futex: 1'),
    'vendor/etc/seccomp_policy/codec2.vendor.ext-arm.policy': blob_fixup()
        .regex_replace(r'(?m)^(?:_llseek|getdents64): 1\n', ''),
    'vendor/etc/thermald-devices.conf': blob_fixup()
        .regex_replace('/sys/class/drm/card0-DSI-1/thermal_hbm_disabled',
                       '/sys/devices/platform/soc/soc:qcom,dsi-display-primary/thermal_hbm_disabled'),
    'vendor/lib64/libril-qc-hal-qmi.so': blob_fixup()
        .binary_regex_replace(b'ro.product.vendor.device', b'ro.vendor.radio.midevice'),
    'vendor/lib64/libwvhidl.so': blob_fixup()
        .add_needed('libcrypto_shim.so'),
    'vendor/lib64/mediadrm/libwvdrmengine.so': blob_fixup()
        .add_needed('libcrypto_shim.so'),
    'vendor/lib64/sensors.mius.proximity.so': blob_fixup()
        .call(fixup_mius_poll_timeout, need_tmp_dir=False),
    'vendor/lib64/hw/camera.qcom.so': blob_fixup()
        .call(fixup_camera_session_streams, need_tmp_dir=False),
    'vendor/lib64/hw/com.qti.chi.override.so': blob_fixup()
        .call(fixup_sat_buffers, need_tmp_dir=False),
    'vendor/etc/init/init.batterysecret.rc': blob_fixup()
        .regex_replace('.*seclabel u:r:batterysecret:s0\n', ''),
    'vendor/etc/libnfc-nci.conf': blob_fixup()
        .add_line_if_missing('LEGACY_MIFARE_READER=1'),
    'vendor/lib/hw/audio.primary.kona.so': blob_fixup()
        .replace_needed('libaudioroute.so', 'libaudioroute-v34.so')
        .call(fixup_audio_acdb_loader, need_tmp_dir=False),
    'vendor/lib/libaudioroute_ext.so': blob_fixup()
        .replace_needed('libaudioroute.so', 'libaudioroute-v34.so'),
    'vendor/lib64/camera/components/com.mi.node.watermark.so': blob_fixup()
        .add_needed('libpiex_shim.so'),
    (
        'vendor/lib64/libalAILDC.so',
        'vendor/lib64/libalLDC.so',
        'vendor/lib64/libalhLDC.so',
    ): blob_fixup()
        .clear_symbol_version('AHardwareBuffer_allocate')
        .clear_symbol_version('AHardwareBuffer_describe')
        .clear_symbol_version('AHardwareBuffer_lock')
        .clear_symbol_version('AHardwareBuffer_release')
        .clear_symbol_version('AHardwareBuffer_unlock'),
    (
        'vendor/lib64/libMIAIHDRhvx_interface.so',
        'vendor/lib64/libarcsoft_hdrplus_hvx_stub.so',
        'vendor/lib64/libarcsoft_super_night_raw.so',
        'vendor/lib64/libmialgo_rfs.so',
    ): blob_fixup()
        .clear_symbol_version('remote_handle_close')
        .clear_symbol_version('remote_handle_invoke')
        .clear_symbol_version('remote_handle_open')
        .clear_symbol_version('remote_handle64_close')
        .clear_symbol_version('remote_handle64_invoke')
        .clear_symbol_version('remote_handle64_open')
        .clear_symbol_version('remote_register_buf_attr'),
    # The camera provider already owns the HIDL threadpool.
    'vendor/lib64/vendor.qti.hardware.camera.postproc@1.0-service-impl.so': blob_fixup()
        .binary_regex_replace(b'\x9A\x0A\x00\x94', b'\x1F\x20\x03\xD5'),
    (
        'vendor/lib/libstagefright_soft_ddpdec.so',
        'vendor/lib/libstagefrightdolby.so',
        'vendor/lib64/libdlbdsservice.so',
        'vendor/lib64/libstagefright_soft_ddpdec.so',
        'vendor/lib64/libstagefrightdolby.so',
    ): blob_fixup()
        .replace_needed('libstagefright_foundation.so', 'libstagefright_foundation-v33.so'),
    'vendor/etc/seccomp_policy/imsrtp.policy': blob_fixup()
        .regex_replace('socket: 1\n', '')
        .regex_replace('\nsigreturn: 1', ''),
    'vendor/lib64/libdpps.so': blob_fixup()
        .replace_needed('libtinyxml2.so', 'libtinyxml2-v34.so'),
    'vendor/etc/configstore/vpp.configstore.xml': blob_fixup()
        .regex_replace(r'(<capability key="enable" value=)"false"/>', r'\g<1>"true"/>'),
}  # fmt: skip


def lib_fixup_vendor_suffix(lib: str, partition: str, *args, **kwargs):
    return f'{lib}_{partition}' if partition == 'vendor' else None


lib_fixups: lib_fixups_user_type = {
    **lib_fixups,
    (
        'com.qualcomm.qti.dpm.api@1.0',
        'libmmosal',
        'vendor.qti.hardware.wifidisplaysession@1.0',
        'vendor.qti.imsrtpservice@3.0',
    ): lib_fixup_vendor_suffix,
}

namespace_imports = [
    'hardware/qcom-caf/common/libqti-perfd-client',
    'hardware/qcom-caf/sm8250',
    'hardware/qcom-caf/wlan',
    'hardware/xiaomi',
    'vendor/qcom/opensource/commonsys-intf/display',
    'vendor/qcom/opensource/commonsys/display',
    'vendor/qcom/opensource/dataservices',
    'vendor/qcom/opensource/display',
    'vendor/xiaomi/alioth',
]

module = ExtractUtilsModule(
    'alioth',
    'xiaomi',
    blob_fixups=blob_fixups,
    lib_fixups=lib_fixups,
    namespace_imports=namespace_imports,
)

if __name__ == '__main__':
    utils = ExtractUtils.device(module)
    utils.run()
