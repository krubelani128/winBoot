#ifndef WINBOOT_USB_IO_H
#define WINBOOT_USB_IO_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef int (*wb_read_blocks_fn)(void *user_ctx, int64_t lba, int32_t block_count, uint8_t *out_buf);
typedef int (*wb_write_blocks_fn)(void *user_ctx, int64_t lba, int32_t block_count, const uint8_t *in_buf);
typedef void (*wb_log_fn)(void *user_ctx, int level, const char *msg);

/**
 * Block-backed I/O context bridging libntfs-3g/mkntfs directly to Android UsbMassStorageTransport
 * (or an in-memory/file block device in Linux host unit tests).
 *
 * Uses a 64 KB write-combining cache and a 64 KB read-ahead cache so transfers respect
 * the proven-safe 64 KB USB OTG limit while minimizing SCSI round-trips.
 */
typedef struct WinBootIoContext {
    wb_read_blocks_fn read_blocks;
    wb_write_blocks_fn write_blocks;
    wb_log_fn log_msg;
    void *user_ctx;

    int64_t partition_start_lba;
    int64_t sector_count;
    int32_t block_size;
    int64_t position;
    int is_open;
    int read_only;

    uint8_t *write_buf;
    int32_t write_buf_cap;
    int64_t write_buf_lba;   /* Relative to partition_start_lba */
    int32_t write_buf_bytes;

    uint8_t *read_buf;
    int32_t read_buf_cap;
    int64_t read_buf_lba;    /* Relative to partition_start_lba */
    int32_t read_buf_bytes;

    char last_error[512];
} WinBootIoContext;

int wb_io_init(
    WinBootIoContext *io,
    int64_t partition_start_lba,
    int64_t sector_count,
    int32_t block_size,
    int read_only,
    wb_read_blocks_fn read_blocks,
    wb_write_blocks_fn write_blocks,
    wb_log_fn log_msg,
    void *user_ctx
);

void wb_io_destroy(WinBootIoContext *io);
int wb_io_flush(WinBootIoContext *io);

/* Sets the active I/O context for ntfs_device_default_io_ops on the calling thread. */
void wb_io_set_active(WinBootIoContext *io);
WinBootIoContext *wb_io_get_active(void);

#ifdef __cplusplus
}
#endif

#endif /* WINBOOT_USB_IO_H */
