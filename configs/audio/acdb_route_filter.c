// SPDX-License-Identifier: Apache-2.0

#define _GNU_SOURCE
#include <errno.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>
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
static const uint32_t kLegacyDap = 69936;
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

static bool readRtacSnapshot(RtacSnapshot* snapshot) {
    const int fd = open("/dev/msm_rtac", O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        return false;
    }
    const int size = ioctl(fd, kGetAdmInfo, snapshot);
    close(fd);

    // Leave the stock loader in charge if the kernel query fails or the ABI differs.
    return size == (int)sizeof(*snapshot) && snapshot->count <= 6;
}

static bool hasMatchingRoute(const RtacSnapshot* snapshot, const Calibration* cal) {
    for (uint32_t i = 0; i < snapshot->count; ++i) {
        const RtacRoute* route = &snapshot->routes[i];
        if (route->acdbId == cal->acdbId && route->topology == cal->topology &&
            route->appType == cal->appType) {
            return true;
        }
    }
    return false;
}

enum { kMaxDapPayload = 4096, kMaxPendingDap = 16 };
static const uint32_t kDapModule = 0x100108db;
static const uint32_t kDapEnable = 0x10904;

typedef struct {
    Calibration config;
    uint32_t size;
    uint32_t data[kMaxDapPayload / sizeof(uint32_t)];
} DapWrite;

typedef struct {
    unsigned count;
    DapWrite writes[kMaxPendingDap];
} DapQueue;

static pthread_mutex_t dapLock = PTHREAD_MUTEX_INITIALIZER;
static DapQueue legacyDap;
static DapQueue deepBufferDap;
static DapWrite fastDapParameters;
static DapWrite fastDapEnable;

// The packed DAP payload begins each record with the module, instance,
// parameter ID, and byte count.
enum { kDapHeaderWords = 4, kDapHeaderBytes = kDapHeaderWords * sizeof(uint32_t) };

static bool isSpeakerDapUpdate(const Calibration* cal, const void* data, uint32_t size) {
    if (cal->persist != 0 || cal->acdbId != kSpeakerAcdbId || cal->sampleRate != 48000 ||
        cal->type != 0 || cal->topology != kSpeakerTopology || cal->instance != 0 ||
        (cal->appType != kLegacyDap && cal->appType != kDeepBuffer)) {
        return false;
    }
    if (cal->module == kDapModule && cal->parameter == kDapEnable) {
        return size == sizeof(uint32_t);
    }
    if (cal->module != 0 || cal->parameter != 0 || size == 0 || size > kMaxDapPayload) {
        return false;
    }

    // doCommit sends a batch of instance-aware ADM parameter records.
    const uint8_t* bytes = data;
    for (uint32_t offset = 0; offset < size;) {
        uint32_t header[kDapHeaderWords];
        if (size - offset < sizeof(header)) {
            return false;
        }
        memcpy(header, bytes + offset, sizeof(header));
        const uint32_t payloadSize = header[3];
        if (header[0] != kDapModule || header[1] != 0 || payloadSize == 0 ||
            payloadSize % sizeof(uint32_t) != 0 || payloadSize > size - offset - sizeof(header)) {
            return false;
        }
        offset += sizeof(header) + payloadSize;
    }
    return true;
}

static bool enqueueDap(DapQueue* queue, const Calibration* cal, const void* data, uint32_t size) {
    // Collapse repeated writes to the same DAP enable state. Keep parameter batches ordered.
    if (cal->parameter == kDapEnable) {
        for (unsigned i = 0; i < queue->count; ++i) {
            if (queue->writes[i].config.parameter == kDapEnable) {
                --queue->count;
                memmove(&queue->writes[i], &queue->writes[i + 1],
                        (queue->count - i) * sizeof(DapWrite));
                break;
            }
        }
    }
    if (queue->count == kMaxPendingDap) {
        return false;
    }
    DapWrite* write = &queue->writes[queue->count++];
    write->config = *cal;
    write->size = size;
    memcpy(write->data, data, size);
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

static void flushDap(DapQueue* queue, const RtacSnapshot* snapshot) {
    unsigned sent = 0;
    for (; sent < queue->count; ++sent) {
        DapWrite* write = &queue->writes[sent];
        if (!hasMatchingRoute(snapshot, &write->config)) {
            break;
        }
        const int status = setStockCalibration(&write->config, write->data, write->size);
        if (status == -100) {
            // The route disappeared after the snapshot. Retry on the next route setup.
            break;
        }
    }
    if (sent != 0) {
        queue->count -= sent;
        memmove(queue->writes, &queue->writes[sent], queue->count * sizeof(DapWrite));
    }
}

static bool cacheFastDapParameters(const Calibration* cal, const void* data, uint32_t size) {
    // Retain the latest value for each parameter because Dolby can commit a
    // partial batch. Commit the merged state only if the whole batch fits.
    DapWrite merged = fastDapParameters;
    const uint8_t* incoming = data;
    uint8_t* cached = (uint8_t*)merged.data;
    for (uint32_t offset = 0; offset < size;) {
        uint32_t header[kDapHeaderWords];
        memcpy(header, incoming + offset, sizeof(header));
        const uint32_t length = kDapHeaderBytes + header[3];
        for (uint32_t i = 0; i < merged.size;) {
            const uint32_t* record = &merged.data[i / sizeof(uint32_t)];
            const uint32_t oldLength = kDapHeaderBytes + record[3];
            if (record[2] == header[2]) {
                merged.size -= oldLength;
                memmove(cached + i, cached + i + oldLength, merged.size - i);
                break;
            }
            i += oldLength;
        }
        if (length > kMaxDapPayload - merged.size) {
            return false;
        }
        memcpy(cached + merged.size, incoming + offset, length);
        merged.size += length;
        offset += length;
    }
    merged.config = *cal;
    fastDapParameters = merged;
    return true;
}

static void cacheFastDap(const Calibration* cal, const void* data, uint32_t size) {
    if (cal->parameter == kDapEnable) {
        fastDapEnable.config = *cal;
        fastDapEnable.size = size;
        memcpy(fastDapEnable.data, data, size);
    } else if (!cacheFastDapParameters(cal, data, size)) {
        // Avoid replaying stale parameter values if a future update exceeds
        // the stock batch capacity. Current writes still reach active routes.
        fastDapParameters.size = 0;
    }
}

static void replayFastDap(const RtacSnapshot* snapshot, DapWrite* write) {
    if (write->size != 0 && hasMatchingRoute(snapshot, &write->config)) {
        setStockCalibration(&write->config, write->data, write->size);
    }
}

int acdb_loader_set_audio_cal_v2(void* config, void* data, uint32_t size) {
    pthread_once(&resolveOnce, resolveStockSetCalibration);
    if (!setStockCalibration) {
        return -ENOSYS;
    }
    if (!config || !data) {
        return setStockCalibration(config, data, size);
    }

    const Calibration* cal = config;
    const bool channelUpdate = size == sizeof(uint32_t) && isSpeakerChannelUpdate(cal);
    const bool dapUpdate = isSpeakerDapUpdate(cal, data, size);
    if (!channelUpdate && !dapUpdate) {
        return setStockCalibration(config, data, size);
    }

    // Serialize route snapshots with queue updates so an older state cannot
    // be replayed after a newer one.
    pthread_mutex_lock(&dapLock);
    DapQueue* queue = cal->appType == kDeepBuffer ? &deepBufferDap : &legacyDap;
    const bool fastDapUpdate = dapUpdate && cal->appType == kDeepBuffer;
    Calibration fast = *cal;
    if (fastDapUpdate) {
        // The Dolby driver sends its current speaker state to the deep-buffer profile.
        fast.appType = kLowLatency;
        cacheFastDap(&fast, data, size);
    }
    RtacSnapshot snapshot = {0};
    if (!readRtacSnapshot(&snapshot)) {
        const int status = setStockCalibration(config, data, size);
        if (dapUpdate && status == 0) {
            // A successful direct write supersedes the unverified backlog.
            queue->count = 0;
        }
        pthread_mutex_unlock(&dapLock);
        return status;
    }

    // The audio HAL sends channel updates after opening PCM, when the
    // matching ADM route is visible in RTAC.
    flushDap(&legacyDap, &snapshot);
    flushDap(&deepBufferDap, &snapshot);
    const bool active = hasMatchingRoute(&snapshot, cal);
    int status = 0;
    if (dapUpdate) {
        if (fastDapUpdate && hasMatchingRoute(&snapshot, &fast)) {
            setStockCalibration(&fast, data, size);
        }
        if ((active && queue->count == 0) || !enqueueDap(queue, cal, data, size)) {
            status = setStockCalibration(config, data, size);
            if (status == -100 && active && enqueueDap(queue, cal, data, size)) {
                status = 0;
            } else if (status == 0) {
                queue->count = 0;
            }
        }
    } else {
        if (cal->topology == kSpeakerTopology) {
            // The first speaker channel update follows PCM setup. Reapply
            // the latest DAP state when a new low-latency route can receive it.
            replayFastDap(&snapshot, &fastDapParameters);
            replayFastDap(&snapshot, &fastDapEnable);
        }
        if (active) {
            status = setStockCalibration(config, data, size);
        }
    }
    pthread_mutex_unlock(&dapLock);
    return status;
}
