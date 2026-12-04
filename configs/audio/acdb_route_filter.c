// SPDX-License-Identifier: Apache-2.0

#define _GNU_SOURCE
#include <errno.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <pthread.h>
#include <sys/ioctl.h>
#include <unistd.h>

// Layout used by the pinned Qualcomm acdb_loader_set_audio_cal_v2 ABI.
typedef struct {
    uint32_t persist;
    uint32_t soundDevice;
    uint32_t device;
    uint32_t acdbId;
    uint32_t appType;
    uint32_t topology;
    uint32_t sampleRate;
    uint32_t type;
    uint32_t module;
    uint16_t instance;
    uint16_t reserved;
    uint32_t parameter;
} Calibration;
_Static_assert(sizeof(Calibration) == 44, "Unexpected ABI layout");
_Static_assert(offsetof(Calibration, parameter) == 40, "Unexpected ABI layout");

// Fixed-width layout returned by the alioth kernel's read-only ADM info ioctl.
typedef struct {
    uint32_t id;
    uint32_t topology;
    uint32_t appType;
} RtacStream;
typedef struct {
    uint32_t topology;
    uint32_t afeTopology;
    uint32_t port;
    uint32_t copp;
    uint32_t streamCount;
    uint32_t appType;
    uint32_t acdbId;
    RtacStream streams[8];
} RtacRoute;
typedef struct {
    uint32_t count;
    RtacRoute routes[6];
} RtacSnapshot;
_Static_assert(sizeof(RtacRoute) == 124, "Unexpected ABI layout");
_Static_assert(sizeof(RtacSnapshot) == 748, "Unexpected ABI layout");

static const uint32_t kSpeaker = 2;
static const uint32_t kSpeakerAcdbId = 10011;
static const uint32_t kLowLatency = 69937;
static const uint32_t kDeepBuffer = 69940;
static const uint32_t kSpeakerTopology = 0x1000a100;
static const uint32_t kAlternateTopology = 0x1000a106;
static const unsigned long kGetAdmInfo = _IOR('a', 207, void*);

static bool isSpeakerChannelUpdate(const Calibration* cal) {
    if (cal->persist != 0 || cal->soundDevice != kSpeaker || cal->acdbId != kSpeakerAcdbId ||
        cal->sampleRate != 48000 || cal->type != 0 || cal->instance != 0) {
        return false;
    }
    if (cal->topology == kSpeakerTopology && cal->module == kAlternateTopology) {
        return cal->appType == kDeepBuffer && cal->parameter == 0x1000a198;
    }
    return cal->topology == kAlternateTopology && cal->module == kSpeakerTopology &&
           ((cal->parameter == 0x1000a110 &&
             (cal->appType == kDeepBuffer || cal->appType == kLowLatency)) ||
            (cal->parameter == 0x1000a114 && cal->appType == kLowLatency));
}

static bool isInactive(const Calibration* cal) {
    const int fd = open("/dev/msm_rtac", O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        return false;
    }
    RtacSnapshot snapshot = {0};
    const int size = ioctl(fd, kGetAdmInfo, &snapshot);
    close(fd);

    // Leave the stock loader in charge if the kernel query fails or the ABI differs.
    if (size != (int)sizeof(snapshot) || snapshot.count > 6) {
        return false;
    }
    for (uint32_t i = 0; i < snapshot.count; ++i) {
        const RtacRoute* route = &snapshot.routes[i];
        if (route->acdbId == cal->acdbId && route->topology == cal->topology &&
            route->appType == cal->appType) {
            return false;
        }
    }
    return true;
}

typedef int (*SetCalibration)(void*, void*, uint32_t);
static SetCalibration setStockCalibration;
static pthread_once_t resolveOnce = PTHREAD_ONCE_INIT;

// This reference retains the stock loader as a dependency, so dlsym on
// this bridge can still find the other unwrapped ACDB entry points.
extern int acdb_loader_adsp_set_audio_cal(void*, void*, uint32_t);

static void resolveStockSetCalibration(void) {
    Dl_info info;
    if (!dladdr((const void*)&acdb_loader_adsp_set_audio_cal, &info)) {
        return;
    }
    void* stock = dlopen(info.dli_fname, RTLD_NOW | RTLD_NOLOAD);
    if (stock) {
        setStockCalibration = (SetCalibration)dlsym(stock, "acdb_loader_set_audio_cal_v2");
        dlclose(stock);
    }
}

int acdb_loader_set_audio_cal_v2(void* config, void* data, uint32_t size) {
    pthread_once(&resolveOnce, resolveStockSetCalibration);
    if (!setStockCalibration) {
        return -ENOSYS;
    }
    if (config && data && size == sizeof(uint32_t)) {
        const Calibration* cal = config;
        if (isSpeakerChannelUpdate(cal) && isInactive(cal)) {
            return 0;
        }
    }
    return setStockCalibration(config, data, size);
}
