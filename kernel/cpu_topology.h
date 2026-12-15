// SPDX-License-Identifier: GPL-3.0-or-later

// Host CPU performance-tier and cluster discovery shared by ikernel, gpu-host, and
// app/jni/display.c. Plain C, zero heap allocations (safe in early-boot paths), and
// compiles as C11, C++17, and C++20 with -fno-exceptions -fno-rtti.
#pragma once

#include <fcntl.h>
#include <sched.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <unistd.h>

#ifdef __cplusplus
extern "C" {
#endif

enum CpuTopologySource {
  kCpuTopoFallback = 0,
  kCpuTopoCpufreq = 1,
  kCpuTopoCapacity = 2,
};

struct CpuTopology {
  int source;           // enum CpuTopologySource
  int configured_cpus;  // >= 1
  int online_cpus;      // >= 1
  int clusters;         // >= 1
  int nperflevels;      // 1 (homogeneous/fallback) or 2 (P + E)
  int p_cpus;           // perflevel0 configured count (0 when nperflevels == 1)
  int e_cpus;           // perflevel1 configured count (0 when nperflevels == 1)
  cpu_set_t p_mask;
  cpu_set_t e_mask;
};

struct CpuTopoDirent64 {
  uint64_t d_ino;
  int64_t d_off;
  unsigned short d_reclen;
  unsigned char d_type;
  char d_name[1];
};

static inline int cpu_topo_read_file(const char* path, char* buf, size_t cap) {
  int fd = open(path, O_RDONLY | O_CLOEXEC);
  if (fd < 0) return -1;
  ssize_t n = read(fd, buf, cap - 1);
  close(fd);
  if (n <= 0) return -1;
  buf[n] = '\0';
  return (int)n;
}

static inline long cpu_topo_read_long(const char* path) {
  char buf[64];
  if (cpu_topo_read_file(path, buf, sizeof buf) <= 0) return -1;
  char* end = NULL;
  long v = strtol(buf, &end, 10);
  if (end == buf) return -1;
  return v;
}

static inline int cpu_topo_parse_cpulist(const char* s, cpu_set_t* mask) {
  int count = 0;
  const char* p = s;
  while (*p) {
    while (*p == ' ' || *p == ',' || *p == '\t' || *p == '\n' || *p == '\r') ++p;
    if (!*p) break;
    char* end = NULL;
    long a = strtol(p, &end, 10);
    if (end == p) break;
    p = end;
    long b = a;
    if (*p == '-') {
      long hi = strtol(p + 1, &end, 10);
      if (end > p + 1) {
        b = hi;
        p = end;
      }
    }
    if (a < 0) a = 0;
    if (b >= CPU_SETSIZE) b = CPU_SETSIZE - 1;
    for (long c = a; c <= b; ++c) {
      if (!CPU_ISSET((int)c, mask)) {
        CPU_SET((int)c, mask);
        ++count;
      }
    }
  }
  return count;
}

static inline int cpu_topo_parse_cpu_dir(const char* name) {
  if (name[0] != 'c' || name[1] != 'p' || name[2] != 'u') return -1;
  if (name[3] < '0' || name[3] > '9') return -1;
  const char* p = name + 3;
  int id = 0;
  while (*p >= '0' && *p <= '9') {
    id = id * 10 + (*p - '0');
    if (id >= CPU_SETSIZE) return -1;
    ++p;
  }
  return *p == '\0' ? id : -1;
}

static inline const char* cpu_topology_source_name(int source) {
  switch (source) {
    case kCpuTopoCpufreq:
      return "cpufreq";
    case kCpuTopoCapacity:
      return "cpu_capacity";
    default:
      return "fallback";
  }
}

static inline void cpu_topology_format_mask(const cpu_set_t* mask, char* buf, size_t cap) {
  if (!cap) return;
  buf[0] = '\0';
  size_t pos = 0;
  int first = 1;
  int c = 0;
  while (c < CPU_SETSIZE) {
    if (!CPU_ISSET(c, mask)) {
      ++c;
      continue;
    }
    int start = c;
    while (c + 1 < CPU_SETSIZE && CPU_ISSET(c + 1, mask)) ++c;
    int end = c;
    int wrote;
    if (start == end) {
      wrote = snprintf(buf + pos, cap - pos, "%s%d", first ? "" : ",", start);
    } else {
      wrote = snprintf(buf + pos, cap - pos, "%s%d-%d", first ? "" : ",", start, end);
    }
    if (wrote < 0 || (size_t)wrote >= cap - pos) {
      buf[cap - 1] = '\0';
      return;
    }
    pos += (size_t)wrote;
    first = 0;
    ++c;
  }
  if (first && cap > 4) snprintf(buf, cap, "none");
}

// Discovers host CPU topology under `sysfs_cpu_root` (e.g. "/sys/devices/system/cpu").
// When `configured_override` / `online_override` are > 0 they are used instead of sysconf().
static inline void cpu_topology_discover_at(const char* sysfs_cpu_root, int configured_override,
                                            int online_override, struct CpuTopology* out) {
  memset(out, 0, sizeof *out);
  CPU_ZERO(&out->p_mask);
  CPU_ZERO(&out->e_mask);

  long conf = configured_override > 0 ? configured_override : sysconf(_SC_NPROCESSORS_CONF);
  long onln = online_override > 0 ? online_override : sysconf(_SC_NPROCESSORS_ONLN);
  if (conf < 1) conf = 1;
  if (onln < 1) onln = conf;
  if (onln > conf) onln = conf;
  out->configured_cpus = (int)conf;
  out->online_cpus = (int)onln;
  out->clusters = 1;
  out->nperflevels = 1;
  out->source = kCpuTopoFallback;

  if (!sysfs_cpu_root || !sysfs_cpu_root[0]) return;

  // Step 1: Probe cpufreq/policy*/cpuinfo_max_freq + related_cpus.
  enum { kMaxPols = 32 };
  struct {
    long max_khz;
    cpu_set_t mask;
    int count;
  } pols[kMaxPols];
  int npol = 0;
  long min_khz = 0, max_khz = 0;

  char dirpath[256];
  int nlen = snprintf(dirpath, sizeof dirpath, "%s/cpufreq", sysfs_cpu_root);
  if (nlen > 0 && (size_t)nlen < sizeof dirpath) {
    int dfd = open(dirpath, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (dfd >= 0) {
      char dbuf[4096];
      for (;;) {
        long nread = syscall(SYS_getdents64, dfd, dbuf, sizeof dbuf);
        if (nread <= 0) break;
        long off = 0;
        while (off < nread && npol < kMaxPols) {
          const struct CpuTopoDirent64* e = (const struct CpuTopoDirent64*)(dbuf + off);
          off += e->d_reclen;
          if (strncmp(e->d_name, "policy", 6) != 0) continue;
          char path[320], buf[256];
          int plen = snprintf(path, sizeof path, "%s/cpufreq/%s/cpuinfo_max_freq", sysfs_cpu_root, e->d_name);
          if (plen <= 0 || (size_t)plen >= sizeof path) continue;
          long khz = cpu_topo_read_long(path);
          if (khz <= 0) continue;
          plen = snprintf(path, sizeof path, "%s/cpufreq/%s/related_cpus", sysfs_cpu_root, e->d_name);
          if (plen <= 0 || (size_t)plen >= sizeof path) continue;
          if (cpu_topo_read_file(path, buf, sizeof buf) <= 0) continue;
          CPU_ZERO(&pols[npol].mask);
          int cnt = cpu_topo_parse_cpulist(buf, &pols[npol].mask);
          if (cnt <= 0) continue;
          pols[npol].max_khz = khz;
          pols[npol].count = cnt;
          if (min_khz == 0 || khz < min_khz) min_khz = khz;
          if (khz > max_khz) max_khz = khz;
          ++npol;
        }
        if (npol >= kMaxPols) break;
      }
      close(dfd);
    }
  }

  if (npol >= 2 && max_khz > min_khz + min_khz / 10) {
    for (int i = 0; i < npol; ++i) {
      int is_p = pols[i].max_khz > min_khz + min_khz / 20;
      cpu_set_t* dst = is_p ? &out->p_mask : &out->e_mask;
      for (int c = 0; c < CPU_SETSIZE; ++c) {
        if (CPU_ISSET(c, &pols[i].mask)) CPU_SET(c, dst);
      }
    }
    out->p_cpus = CPU_COUNT(&out->p_mask);
    out->e_cpus = CPU_COUNT(&out->e_mask);
    if (out->p_cpus > 0 && out->e_cpus > 0) {
      out->source = kCpuTopoCpufreq;
      out->clusters = npol;
      out->nperflevels = 2;
      return;
    }
    CPU_ZERO(&out->p_mask);
    CPU_ZERO(&out->e_mask);
    out->p_cpus = 0;
    out->e_cpus = 0;
  }

  // Step 2: Fallback to cpu*/cpu_capacity when cpufreq is unavailable or finds no tiers.
  enum { kMaxCapCpus = 128 };
  struct {
    int cpu;
    long cap;
  } caps[kMaxCapCpus];
  int ncap = 0;
  long min_cap = 0, max_cap = 0;
  long distinct_caps[kMaxPols];
  int ndistinct = 0;

  int cfd = open(sysfs_cpu_root, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
  if (cfd >= 0) {
    char dbuf[4096];
    for (;;) {
      long nread = syscall(SYS_getdents64, cfd, dbuf, sizeof dbuf);
      if (nread <= 0) break;
      long off = 0;
      while (off < nread && ncap < kMaxCapCpus) {
        const struct CpuTopoDirent64* e = (const struct CpuTopoDirent64*)(dbuf + off);
        off += e->d_reclen;
        int cpu = cpu_topo_parse_cpu_dir(e->d_name);
        if (cpu < 0) continue;
        char path[320];
        int plen = snprintf(path, sizeof path, "%s/%s/cpu_capacity", sysfs_cpu_root, e->d_name);
        if (plen <= 0 || (size_t)plen >= sizeof path) continue;
        long cap = cpu_topo_read_long(path);
        if (cap <= 0) continue;
        caps[ncap].cpu = cpu;
        caps[ncap].cap = cap;
        ++ncap;
        if (min_cap == 0 || cap < min_cap) min_cap = cap;
        if (cap > max_cap) max_cap = cap;
        int seen = 0;
        for (int j = 0; j < ndistinct; ++j) {
          if (distinct_caps[j] == cap) {
            seen = 1;
            break;
          }
        }
        if (!seen && ndistinct < kMaxPols) distinct_caps[ndistinct++] = cap;
      }
      if (ncap >= kMaxCapCpus) break;
    }
    close(cfd);
  }

  if (ncap >= 2 && max_cap > min_cap + min_cap / 10) {
    for (int i = 0; i < ncap; ++i) {
      if (caps[i].cap > min_cap + min_cap / 20)
        CPU_SET(caps[i].cpu, &out->p_mask);
      else
        CPU_SET(caps[i].cpu, &out->e_mask);
    }
    out->p_cpus = CPU_COUNT(&out->p_mask);
    out->e_cpus = CPU_COUNT(&out->e_mask);
    if (out->p_cpus > 0 && out->e_cpus > 0) {
      out->source = kCpuTopoCapacity;
      out->clusters = npol > ndistinct ? npol : (ndistinct > 0 ? ndistinct : 2);
      out->nperflevels = 2;
      return;
    }
    CPU_ZERO(&out->p_mask);
    CPU_ZERO(&out->e_mask);
    out->p_cpus = 0;
    out->e_cpus = 0;
  }

  // Homogeneous or unreadable sysfs: 1 performance level, >= 1 cluster.
  out->clusters = npol > 0 ? npol : 1;
  out->nperflevels = 1;
  out->source = kCpuTopoFallback;
}

static inline void cpu_topology_discover(struct CpuTopology* out) {
  cpu_topology_discover_at("/sys/devices/system/cpu", 0, 0, out);
}

// Counts how many CPUs in `mask` are currently online under `sysfs_cpu_root`, falling back to
// `fallback_count` if sysfs online nodes cannot be read.
static inline int cpu_topology_count_online_at(const char* sysfs_cpu_root, const cpu_set_t* mask,
                                               int fallback_count) {
  int total = CPU_COUNT(mask);
  if (total <= 0) return 0;
  if (!sysfs_cpu_root || !sysfs_cpu_root[0]) return fallback_count;
  int online = 0;
  int saw_any = 0;
  for (int c = 0; c < CPU_SETSIZE; ++c) {
    if (!CPU_ISSET(c, mask)) continue;
    char path[320];
    int plen = snprintf(path, sizeof path, "%s/cpu%d/online", sysfs_cpu_root, c);
    if (plen <= 0 || (size_t)plen >= sizeof path) continue;
    long v = cpu_topo_read_long(path);
    if (v >= 0) {
      saw_any = 1;
      if (v > 0) ++online;
    } else if (c == 0) {
      // cpu0 typically has no `online` file on Linux/Android because it is non-hotpluggable.
      ++online;
    }
  }
  return saw_any ? online : fallback_count;
}

// Counts online performance-tier (perflevel0) CPUs under `sysfs_cpu_root`, preserving a valid
// zero count when sysfs online nodes report all P-cores offline while falling back to a non-zero
// estimate when sysfs online nodes cannot be read.
static inline int cpu_topology_perflevel0_online_at(const char* sysfs_cpu_root,
                                                    const struct CpuTopology* topo,
                                                    int online_cpus) {
  if (online_cpus < 1) online_cpus = 1;
  if (topo->nperflevels < 2) return online_cpus;
  int fallback = topo->p_cpus < online_cpus ? topo->p_cpus : online_cpus;
  if (fallback < 1) fallback = 1;
  int p = cpu_topology_count_online_at(sysfs_cpu_root, &topo->p_mask, fallback);
  if (p < 0) return fallback;
  return p > online_cpus ? online_cpus : p;
}

// Guest process scheduling tiers for heterogeneous big.LITTLE hosts (e.g. Exynos 2400e 4E+6P).
enum CpuSchedTier {
  kCpuSchedDefault = 0,     // foreground apps and ordinary daemons: full inherited affinity, nice 0
  kCpuSchedCompositor = 1,  // display compositor (backboardd, WindowServer): P-cores, nice -6
  kCpuSchedUi = 2,          // system UI shell (SpringBoard, ClarityBoard): P-cores, nice -4
  kCpuSchedBackground = 3,  // widget/poster .appex extensions, chronod: E-cores, nice +10
  kCpuSchedThrottle = 4,    // heavy background capture daemon (cameracaptured): full affinity, nice +8
};

// Classifies a guest executable path into a scheduling tier.
static inline int cpu_sched_classify_path(const char* path) {
  if (!path || !path[0]) return kCpuSchedDefault;
  const char* slash = strrchr(path, '/');
  const char* base = slash ? slash + 1 : path;
  if (strcmp(base, "backboardd") == 0 || strcmp(base, "WindowServer") == 0)
    return kCpuSchedCompositor;
  if (strcmp(base, "SpringBoard") == 0 || strcmp(base, "ClarityBoard") == 0)
    return kCpuSchedUi;
  if (strcmp(base, "cameracaptured") == 0)
    return kCpuSchedThrottle;
  if (strcmp(base, "chronod") == 0 || strcmp(base, "duetexpertd") == 0 ||
      strcmp(base, "suggestd") == 0 || strcmp(base, "siriknowledged") == 0 ||
      strcmp(base, "triald") == 0 || strcmp(base, "analyticsd") == 0 ||
      strcmp(base, "biomesyncd") == 0 || strstr(path, ".appex/") != NULL)
    return kCpuSchedBackground;
  return kCpuSchedDefault;
}

// Maps a Darwin pthread_priority_t (bits 8..13 hold the 1-hot QoS class) to a scheduling tier.
// Returns -1 when no QoS class bit is set (unspecified).
static inline int cpu_sched_tier_from_pthread_priority(uint32_t prio) {
  const uint32_t qos_bits = (prio >> 8) & 0x3fu;
  if (qos_bits & 0x30u) return kCpuSchedUi;          // USER_INTERACTIVE (0x20) | USER_INITIATED (0x10)
  if (qos_bits & 0x08u) return kCpuSchedDefault;     // DEFAULT / LEGACY (0x08)
  if (qos_bits & 0x07u) return kCpuSchedBackground;  // UTILITY (0x04) | BACKGROUND (0x02) | MAINTENANCE (0x01)
  return -1;
}

// XNU bsd/pthread/bsdthread_private.h:39-48 and libpthread/src/qos.c:289:
// BSDTHREAD_CTL_SET_SELF (0x100) carries (priority, voucher, flags), where
// _PTHREAD_SET_SELF_QOS_FLAG (0x1) indicates arg1 holds a pthread_priority_t QoS update.
// Returns the scheduling tier or -1 when the call does not update self QoS.
static inline int cpu_sched_bsdthread_ctl_qos_tier(uint64_t cmd, uint64_t arg1, uint64_t flags) {
  static const uint64_t kBsdthreadCtlSetSelf = 0x100;
  static const uint64_t kPthreadSetSelfQosFlag = 0x1;
  if (cmd != kBsdthreadCtlSetSelf || (flags & kPthreadSetSelfQosFlag) == 0) return -1;
  return cpu_sched_tier_from_pthread_priority((uint32_t)arg1);
}

// Darwin libpthread src/pthread.c:248-254, 1540-1549 and src/qos.c:122-129:
// PTHREAD_START_QOSCLASS (0x08000000) encodes pthread_priority_t in bits 0..23 of
// bsdthread_create's flags (0x02000000 is PTHREAD_START_SETSCHED, not QoS).
// Returns the target scheduling tier, defaulting to kCpuSchedDefault so newly created
// threads reset any creator E-core affinity.
static inline int cpu_sched_bsdthread_create_qos_tier(uint32_t flags) {
  static const uint32_t kPthreadStartQosClass = 0x08000000u;
  if ((flags & kPthreadStartQosClass) == 0) return kCpuSchedDefault;
  const int tier = cpu_sched_tier_from_pthread_priority(flags & 0x00ffffffu);
  return tier >= 0 ? tier : kCpuSchedDefault;
}

// Decodes a workqueue upcall_flags QoS index (PRIO_QOS = 0x4000, bits 0..11 hold 1..6)
// so a reused worker resets any prior utility/background E-core affinity to the new
// request's QoS tier (or kCpuSchedDefault when unspecified).
static inline int cpu_sched_wq_upcall_qos_tier(uint32_t upcall_flags) {
  static const uint32_t kWqPrioQosFlag = 0x00004000u;
  if ((upcall_flags & kWqPrioQosFlag) == 0) return kCpuSchedDefault;
  const uint32_t qos = upcall_flags & 0xfffu;
  if (qos >= 5u) return kCpuSchedUi;          // USER_INITIATED (5), USER_INTERACTIVE (6)
  if (qos >= 1u && qos <= 3u) return kCpuSchedBackground;  // MAINT (1), BG (2), UTILITY (3)
  return kCpuSchedDefault;
}

// Returns the target Linux nice value for a scheduling tier.
static inline int cpu_sched_nice_for_tier(int tier) {
  switch (tier) {
    case kCpuSchedCompositor:
      return -6;
    case kCpuSchedUi:
      return -4;
    case kCpuSchedBackground:
      return 10;
    case kCpuSchedThrottle:
      return 8;
    default:
      return 0;
  }
}

// Computes the effective CPU affinity mask for `tier` intersected with `base_mask`.
// Returns 1 if `out_mask` is a strict subset of `base_mask`, or 0 if `out_mask` equals `base_mask`
// (including on homogeneous CPUs, <4 P-cores, or when the preferred tier has no overlap with `base_mask`).
static inline int cpu_sched_affinity_for_tier(const struct CpuTopology* topo, int tier,
                                              const cpu_set_t* base_mask, cpu_set_t* out_mask) {
  *out_mask = *base_mask;
  if (!topo || topo->nperflevels < 2 || topo->p_cpus < 4) return 0;
  const cpu_set_t* want = NULL;
  if (tier == kCpuSchedCompositor || tier == kCpuSchedUi) {
    want = &topo->p_mask;
  } else if (tier == kCpuSchedBackground && topo->e_cpus >= 2) {
    want = &topo->e_mask;
  }
  if (!want) return 0;
  cpu_set_t eff;
  CPU_ZERO(&eff);
  CPU_AND(&eff, want, base_mask);
  if (CPU_COUNT(&eff) <= 0) return 0;
  *out_mask = eff;
  return CPU_COUNT(&eff) < CPU_COUNT(base_mask) ? 1 : 0;
}

#ifdef __cplusplus
}
#endif
