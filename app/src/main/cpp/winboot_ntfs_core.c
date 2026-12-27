#include "config.h"
#include "winboot_ntfs_core.h"

#include <errno.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include "attrib.h"
#include "device.h"
#include "dir.h"
#include "inode.h"
#include "logging.h"
#include "unistr.h"
#include "volume.h"

/* Entry point from ntfsprogs/mkntfs.c compiled with -Dmain=mkntfs_main */
extern int mkntfs_main(int argc, char *argv[]);
extern int optind;
extern int opterr;

struct WinBootNtfsVolume {
    WinBootIoContext *io;
    ntfs_volume *vol;
    char last_error[512];
};

struct WinBootNtfsFile {
    WinBootNtfsVolume *owner;
    ntfs_inode *ni;
    ntfs_attr *na;
    int64_t offset;
};

static int wb_log_bridge(const char *function, const char *file, int line,
                         u32 level, void *data, const char *format, va_list args) {
    (void)function;
    (void)file;
    (void)line;
    (void)data;
    WinBootIoContext *io = wb_io_get_active();
    if (!io || !io->log_msg) return 0;

    int mapped = 0; /* INFO */
    if (level & (NTFS_LOG_LEVEL_ERROR | NTFS_LOG_LEVEL_CRITICAL | NTFS_LOG_LEVEL_PERROR)) {
        mapped = 2; /* ERROR */
    } else if (level & NTFS_LOG_LEVEL_WARNING) {
        mapped = 1; /* WARN */
    } else if (!(level & (NTFS_LOG_LEVEL_INFO | NTFS_LOG_LEVEL_QUIET))) {
        return 0; /* Suppress noisy debug/trace spam */
    }

    char buf[512];
    vsnprintf(buf, sizeof(buf), format, args);
    size_t len = strlen(buf);
    while (len > 0 && (buf[len - 1] == '\n' || buf[len - 1] == '\r')) {
        buf[--len] = '\0';
    }
    if (len > 0) {
        io->log_msg(io->user_ctx, mapped, buf);
        if (mapped == 2) {
            snprintf(io->last_error, sizeof(io->last_error), "%s", buf);
        }
    }
    return (int)len;
}

static void wb_set_vol_err(WinBootNtfsVolume *v, const char *msg) {
    if (!v) return;
    snprintf(v->last_error, sizeof(v->last_error), "%s", msg ? msg : "NTFS error");
}

static int wb_ensure_utf8(void) {
    /* On Android Bionic & modern Linux, NULL or UTF-8 handles Unicode filenames cleanly. */
    ntfs_set_char_encoding("UTF-8");
    return 0;
}

int wb_ntfs_format(WinBootIoContext *io, const char *volume_label, int32_t cluster_size) {
    if (!io) return -1;
    wb_ensure_utf8();
    wb_io_set_active(io);
    ntfs_log_set_handler(wb_log_bridge);

    char sec_size_str[32];
    char clus_size_str[32];
    char part_start_str[32];
    char num_sec_str[32];
    snprintf(sec_size_str, sizeof(sec_size_str), "%d", io->block_size);
    snprintf(clus_size_str, sizeof(clus_size_str), "%d", cluster_size > 0 ? cluster_size : 4096);
    snprintf(part_start_str, sizeof(part_start_str), "%lld", (long long)io->partition_start_lba);
    snprintf(num_sec_str, sizeof(num_sec_str), "%lld", (long long)io->sector_count);

    const char *label = (volume_label && volume_label[0]) ? volume_label : "WINBOOT";
    char *argv[] = {
        (char *)"mkntfs",
        (char *)"-f",
        (char *)"-F",
        (char *)"-s", sec_size_str,
        (char *)"-c", clus_size_str,
        (char *)"-p", part_start_str,
        (char *)"-L", (char *)label,
        (char *)"/dev/winboot",
        num_sec_str,
        NULL
    };
    int argc = 13;

    /* Reset POSIX getopt global state so repeated formats in the same process always work. */
    optind = 1;
    opterr = 0;

    int rc = mkntfs_main(argc, argv);
    if (wb_io_flush(io) != 0 && rc == 0) {
        rc = -1;
    }
    wb_io_set_active(NULL);
    return rc;
}

WinBootNtfsVolume *wb_ntfs_open(WinBootIoContext *io, int read_only, char *err_buf, int err_len) {
    if (!io) return NULL;
    wb_ensure_utf8();
    wb_io_set_active(io);
    ntfs_log_set_handler(wb_log_bridge);

    unsigned long mnt_flags = read_only ? NTFS_MNT_RDONLY : 0;
    ntfs_volume *nv = ntfs_mount("/dev/winboot", mnt_flags);
    if (!nv) {
        if (err_buf && err_len > 0) {
            snprintf(
                err_buf,
                (size_t)err_len,
                "%s (errno=%d: %s)",
                io->last_error[0] ? io->last_error : "ntfs_mount failed",
                errno,
                strerror(errno)
            );
        }
        wb_io_set_active(NULL);
        return NULL;
    }

    WinBootNtfsVolume *wrap = (WinBootNtfsVolume *)calloc(1, sizeof(WinBootNtfsVolume));
    if (!wrap) {
        ntfs_umount(nv, FALSE);
        wb_io_set_active(NULL);
        return NULL;
    }
    wrap->io = io;
    wrap->vol = nv;
    return wrap;
}

typedef struct {
    ntfs_volume *vol;
    const ntfschar *target;
    int target_len;
    u64 found_mref;
} CiLookupCtx;

static int wb_ci_filldir(void *dirent, const ntfschar *name, const int name_len,
                         const int name_type, const s64 pos, const MFT_REF mref,
                         const unsigned dt_type) {
    (void)name_type;
    (void)pos;
    (void)dt_type;
    CiLookupCtx *c = (CiLookupCtx *)dirent;
    if (name_len == c->target_len &&
        ntfs_names_are_equal(name, (size_t)name_len, c->target, (size_t)c->target_len,
                             IGNORE_CASE, c->vol->upcase, c->vol->upcase_len)) {
        c->found_mref = mref;
        return 1; /* Stop iteration */
    }
    return 0;
}

static ntfs_inode *wb_open_or_create_child(
    WinBootNtfsVolume *wrap,
    ntfs_inode *dir_ni,
    const char *name,
    mode_t mode,
    int create_if_missing
) {
    ntfschar *uname = NULL;
    int uname_len = ntfs_mbstoucs(name, &uname);
    if (uname_len <= 0 || !uname) {
        wb_set_vol_err(wrap, "Invalid filename encoding.");
        return NULL;
    }

    /* Fast exact lookup first */
    u64 mref = ntfs_inode_lookup_by_name(dir_ni, uname, uname_len);
    if (mref != (u64)-1) {
        free(uname);
        return ntfs_inode_open(wrap->vol, MREF(mref));
    }

    /* Case-insensitive fallback (Windows ISOs mix case like EFI/BOOT/BOOTX64.EFI) */
    CiLookupCtx ctx = {
        .vol = wrap->vol,
        .target = uname,
        .target_len = uname_len,
        .found_mref = (u64)-1
    };
    s64 pos = 0;
    ntfs_readdir(dir_ni, &pos, &ctx, wb_ci_filldir);
    if (ctx.found_mref != (u64)-1) {
        free(uname);
        return ntfs_inode_open(wrap->vol, MREF(ctx.found_mref));
    }

    if (!create_if_missing) {
        free(uname);
        errno = ENOENT;
        return NULL;
    }

    ntfs_inode *created = ntfs_create(dir_ni, 0, uname, (u8)uname_len, mode);
    free(uname);
    if (!created) {
        char msg[256];
        snprintf(msg, sizeof(msg), "Failed to create NTFS entry '%s' (errno=%d: %s)", name, errno, strerror(errno));
        wb_set_vol_err(wrap, msg);
    }
    return created;
}

static int wb_split_path(const char *rel_path, char *copy, size_t copy_sz, char **parts, int max_parts) {
    if (!rel_path || !copy || copy_sz == 0) return -1;
    snprintf(copy, copy_sz, "%s", rel_path);
    int count = 0;
    char *p = copy;
    while (*p) {
        while (*p == '/' || *p == '\\') p++;
        if (!*p) break;
        if (count >= max_parts) return -1;
        parts[count++] = p;
        while (*p && *p != '/' && *p != '\\') p++;
        if (*p) *p++ = '\0';
    }
    return count;
}

int wb_ntfs_mkdir(WinBootNtfsVolume *wrap, const char *rel_path) {
    if (!wrap || !wrap->vol || !rel_path) return -1;
    wb_io_set_active(wrap->io);

    char copy[1024];
    char *parts[64];
    int n = wb_split_path(rel_path, copy, sizeof(copy), parts, 64);
    if (n <= 0) return 0;

    ntfs_inode *cur = ntfs_inode_open(wrap->vol, FILE_root);
    if (!cur) {
        wb_set_vol_err(wrap, "Failed to open NTFS root directory.");
        return -1;
    }

    for (int i = 0; i < n; i++) {
        ntfs_inode *next = wb_open_or_create_child(wrap, cur, parts[i], S_IFDIR, 1);
        ntfs_inode_close(cur);
        if (!next) return -1;
        cur = next;
    }

    ntfs_inode_close(cur);
    return 0;
}

WinBootNtfsFile *wb_ntfs_create_file(WinBootNtfsVolume *wrap, const char *rel_path) {
    if (!wrap || !wrap->vol || !rel_path) return NULL;
    wb_io_set_active(wrap->io);

    char copy[1024];
    char *parts[64];
    int n = wb_split_path(rel_path, copy, sizeof(copy), parts, 64);
    if (n <= 0) {
        wb_set_vol_err(wrap, "Empty NTFS file path.");
        return NULL;
    }

    ntfs_inode *cur = ntfs_inode_open(wrap->vol, FILE_root);
    if (!cur) {
        wb_set_vol_err(wrap, "Failed to open NTFS root directory.");
        return NULL;
    }

    for (int i = 0; i < n - 1; i++) {
        ntfs_inode *next = wb_open_or_create_child(wrap, cur, parts[i], S_IFDIR, 1);
        ntfs_inode_close(cur);
        if (!next) return NULL;
        cur = next;
    }

    ntfs_inode *ni = wb_open_or_create_child(wrap, cur, parts[n - 1], S_IFREG, 1);
    ntfs_inode_close(cur);
    if (!ni) return NULL;

    ntfs_attr *na = ntfs_attr_open(ni, AT_DATA, AT_UNNAMED, 0);
    if (!na) {
        ntfs_inode_close(ni);
        wb_set_vol_err(wrap, "Failed to open NTFS $DATA stream.");
        return NULL;
    }
    if (na->data_size > 0) {
        ntfs_attr_truncate(na, 0);
    }

    WinBootNtfsFile *wf = (WinBootNtfsFile *)calloc(1, sizeof(WinBootNtfsFile));
    if (!wf) {
        ntfs_attr_close(na);
        ntfs_inode_close(ni);
        wb_set_vol_err(wrap, "Out of memory allocating NTFS file handle.");
        return NULL;
    }
    wf->owner = wrap;
    wf->ni = ni;
    wf->na = na;
    wf->offset = 0;
    return wf;
}

int64_t wb_ntfs_write_file(WinBootNtfsFile *file, const uint8_t *data, int64_t len) {
    if (!file || !file->na || !file->owner) return -1;
    if (len <= 0) return 0;
    wb_io_set_active(file->owner->io);

    int64_t written = 0;
    while (written < len) {
        s64 bw = ntfs_attr_pwrite(file->na, file->offset, len - written, data + written);
        if (bw <= 0) {
            char msg[256];
            snprintf(
                msg,
                sizeof(msg),
                "ntfs_attr_pwrite failed at offset %lld (errno=%d: %s)",
                (long long)file->offset,
                errno,
                strerror(errno)
            );
            wb_set_vol_err(file->owner, msg);
            return -1;
        }
        file->offset += bw;
        written += bw;
    }
    return written;
}

int wb_ntfs_close_file(WinBootNtfsFile *file) {
    if (!file) return 0;
    WinBootNtfsVolume *wrap = file->owner;
    if (wrap) wb_io_set_active(wrap->io);
    if (file->na) ntfs_attr_close(file->na);
    int rc = 0;
    if (file->ni) {
        ntfs_inode_mark_dirty(file->ni);
        rc = ntfs_inode_close(file->ni);
    }
    free(file);
    return rc;
}

int64_t wb_ntfs_stat_file(WinBootNtfsVolume *wrap, const char *rel_path) {
    if (!wrap || !wrap->vol || !rel_path) return -1;
    wb_io_set_active(wrap->io);

    char copy[1024];
    char *parts[64];
    int n = wb_split_path(rel_path, copy, sizeof(copy), parts, 64);
    if (n <= 0) return -1;

    ntfs_inode *cur = ntfs_inode_open(wrap->vol, FILE_root);
    if (!cur) return -1;

    for (int i = 0; i < n; i++) {
        ntfs_inode *next = wb_open_or_create_child(wrap, cur, parts[i], 0, 0);
        ntfs_inode_close(cur);
        if (!next) return -1;
        cur = next;
    }

    int64_t size = -1;
    if (!(cur->mrec->flags & MFT_RECORD_IS_DIRECTORY)) {
        ntfs_attr *na = ntfs_attr_open(cur, AT_DATA, AT_UNNAMED, 0);
        if (na) {
            size = (int64_t)na->data_size;
            ntfs_attr_close(na);
        }
    }
    ntfs_inode_close(cur);
    return size;
}

int64_t wb_ntfs_get_used_bytes(WinBootNtfsVolume *wrap) {
    if (!wrap || !wrap->vol) return -1;
    wb_io_set_active(wrap->io);
    if (ntfs_volume_get_free_space(wrap->vol) < 0) return -1;
    s64 used_clusters = wrap->vol->nr_clusters - wrap->vol->free_clusters;
    if (used_clusters < 0) used_clusters = 0;
    return (int64_t)used_clusters * (int64_t)wrap->vol->cluster_size;
}

const char *wb_ntfs_last_error(WinBootNtfsVolume *wrap) {
    if (!wrap) return "Null NTFS volume";
    if (wrap->last_error[0]) return wrap->last_error;
    if (wrap->io && wrap->io->last_error[0]) return wrap->io->last_error;
    return "Unknown NTFS error";
}

int wb_ntfs_close(WinBootNtfsVolume *wrap) {
    if (!wrap) return 0;
    wb_io_set_active(wrap->io);
    int rc = 0;
    if (wrap->vol) {
        rc = ntfs_umount(wrap->vol, FALSE);
        wrap->vol = NULL;
    }
    if (wb_io_flush(wrap->io) != 0 && rc == 0) {
        rc = -1;
    }
    wb_io_set_active(NULL);
    free(wrap);
    return rc;
}
