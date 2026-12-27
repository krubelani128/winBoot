#ifndef WINBOOT_NTFS_CORE_H
#define WINBOOT_NTFS_CORE_H

#include <stdint.h>
#include "winboot_usb_io.h"

#ifdef __cplusplus
extern "C" {
#endif

typedef struct WinBootNtfsVolume WinBootNtfsVolume;
typedef struct WinBootNtfsFile WinBootNtfsFile;

/**
 * Formats the partition described by io as NTFS 3.1 using genuine ntfsprogs/mkntfs.
 * Returns 0 on success, non-zero on failure.
 */
int wb_ntfs_format(WinBootIoContext *io, const char *volume_label, int32_t cluster_size);

/**
 * Mounts the NTFS volume described by io directly via libntfs-3g (no root / no /proc/mounts).
 * Takes ownership of nothing; caller must keep io alive until wb_ntfs_close().
 */
WinBootNtfsVolume *wb_ntfs_open(WinBootIoContext *io, int read_only, char *err_buf, int err_len);

/**
 * Creates a directory (and any missing parent directories) at relative UTF-8 path (e.g. "efi/boot").
 */
int wb_ntfs_mkdir(WinBootNtfsVolume *vol, const char *rel_path);

/**
 * Creates (or replaces) a file at relative UTF-8 path and opens its $DATA stream for 64-bit writes.
 */
WinBootNtfsFile *wb_ntfs_create_file(WinBootNtfsVolume *vol, const char *rel_path);

/**
 * Appends len bytes to the open NTFS file stream. Supports files > 4 GB (64-bit offsets).
 * Returns bytes written on success, or -1 on error.
 */
int64_t wb_ntfs_write_file(WinBootNtfsFile *file, const uint8_t *data, int64_t len);

/**
 * Closes an open NTFS file and flushes its metadata/inode.
 */
int wb_ntfs_close_file(WinBootNtfsFile *file);

/**
 * Looks up relative UTF-8 path and returns exact file size in bytes (>= 0), or -1 if missing/dir.
 */
int64_t wb_ntfs_stat_file(WinBootNtfsVolume *vol, const char *rel_path);

/**
 * Returns total allocated bytes from the NTFS volume $Bitmap, or -1 on error.
 */
int64_t wb_ntfs_get_used_bytes(WinBootNtfsVolume *vol);

/**
 * Returns the last error string recorded on the volume.
 */
const char *wb_ntfs_last_error(WinBootNtfsVolume *vol);

/**
 * Cleanly unmounts the NTFS volume and flushes all cached writes to the USB drive.
 */
int wb_ntfs_close(WinBootNtfsVolume *vol);

#ifdef __cplusplus
}
#endif

#endif /* WINBOOT_NTFS_CORE_H */
