#include "config.h"
#include "winboot_usb_io.h"

#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#ifdef HAVE_SYS_IOCTL_H
#include <sys/ioctl.h>
#endif
#ifdef HAVE_LINUX_FS_H
#include <linux/fs.h>
#endif
#ifdef HAVE_LINUX_HDREG_H
#include <linux/hdreg.h>
#endif

#include "device.h"

#define WB_CACHE_BYTES (64 * 1024) /* Proven-safe 64 KB max USB OTG transfer size */

static _Thread_local WinBootIoContext *tls_active_io = NULL;

void wb_io_set_active(WinBootIoContext *io) {
    tls_active_io = io;
}

WinBootIoContext *wb_io_get_active(void) {
    return tls_active_io;
}

static void wb_set_err(WinBootIoContext *io, const char *msg) {
    if (!io) return;
    snprintf(io->last_error, sizeof(io->last_error), "%s", msg ? msg : "I/O error");
}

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
) {
    if (!io || block_size < 512 || (block_size & (block_size - 1)) != 0 || sector_count <= 0) {
        return -1;
    }
    memset(io, 0, sizeof(*io));
    io->partition_start_lba = partition_start_lba;
    io->sector_count = sector_count;
    io->block_size = block_size;
    io->read_only = read_only;
    io->read_blocks = read_blocks;
    io->write_blocks = write_blocks;
    io->log_msg = log_msg;
    io->user_ctx = user_ctx;

    int32_t cap = (WB_CACHE_BYTES / block_size) * block_size;
    if (cap < block_size) cap = block_size;
    io->write_buf = (uint8_t *)malloc((size_t)cap);
    io->read_buf = (uint8_t *)malloc((size_t)cap);
    if (!io->write_buf || !io->read_buf) {
        wb_io_destroy(io);
        return -1;
    }
    io->write_buf_cap = cap;
    io->read_buf_cap = cap;
    io->write_buf_lba = -1;
    io->read_buf_lba = -1;
    return 0;
}

void wb_io_destroy(WinBootIoContext *io) {
    if (!io) return;
    if (io->write_buf) {
        free(io->write_buf);
        io->write_buf = NULL;
    }
    if (io->read_buf) {
        free(io->read_buf);
        io->read_buf = NULL;
    }
    io->write_buf_bytes = 0;
    io->read_buf_bytes = 0;
}

static void wb_invalidate_read_cache_overlap(WinBootIoContext *io, int64_t rel_lba, int32_t blocks) {
    if (io->read_buf_lba < 0 || io->read_buf_bytes <= 0) return;
    int64_t r_start = io->read_buf_lba;
    int64_t r_end = r_start + (io->read_buf_bytes / io->block_size);
    int64_t w_end = rel_lba + blocks;
    if (rel_lba < r_end && w_end > r_start) {
        io->read_buf_lba = -1;
        io->read_buf_bytes = 0;
    }
}

int wb_io_flush(WinBootIoContext *io) {
    if (!io || io->write_buf_bytes <= 0) return 0;
    int32_t blocks = io->write_buf_bytes / io->block_size;
    int64_t abs_lba = io->partition_start_lba + io->write_buf_lba;
    if (!io->write_blocks || io->write_blocks(io->user_ctx, abs_lba, blocks, io->write_buf) != 0) {
        wb_set_err(io, "Failed to flush write buffer to USB drive.");
        errno = EIO;
        return -1;
    }
    wb_invalidate_read_cache_overlap(io, io->write_buf_lba, blocks);
    io->write_buf_lba = -1;
    io->write_buf_bytes = 0;
    return 0;
}

static int wb_raw_read_sectors(WinBootIoContext *io, int64_t rel_lba, int32_t blocks, uint8_t *out) {
    if (rel_lba < 0 || rel_lba + blocks > io->sector_count) {
        wb_set_err(io, "Read past end of NTFS partition.");
        errno = EIO;
        return -1;
    }
    /* Ensure pending writes covering this range are visible */
    if (io->write_buf_bytes > 0) {
        int64_t w_start = io->write_buf_lba;
        int64_t w_end = w_start + (io->write_buf_bytes / io->block_size);
        if (rel_lba < w_end && rel_lba + blocks > w_start) {
            if (wb_io_flush(io) != 0) return -1;
        }
    }
    int32_t max_blocks = io->read_buf_cap / io->block_size;
    int32_t done = 0;
    while (done < blocks) {
        int32_t chunk = blocks - done;
        if (chunk > max_blocks) chunk = max_blocks;
        int64_t cur_lba = rel_lba + done;
        if (!io->read_blocks || io->read_blocks(
                io->user_ctx,
                io->partition_start_lba + cur_lba,
                chunk,
                out + ((size_t)done * (size_t)io->block_size)) != 0) {
            wb_set_err(io, "Failed to read sectors from USB drive.");
            errno = EIO;
            return -1;
        }
        done += chunk;
    }
    return 0;
}

static int wb_read_single_sector_cached(WinBootIoContext *io, int64_t rel_lba, uint8_t *out) {
    /* Flush write buffer if overlapping */
    if (io->write_buf_bytes > 0) {
        int64_t w_start = io->write_buf_lba;
        int64_t w_end = w_start + (io->write_buf_bytes / io->block_size);
        if (rel_lba >= w_start && rel_lba < w_end) {
            size_t off = (size_t)(rel_lba - w_start) * (size_t)io->block_size;
            memcpy(out, io->write_buf + off, (size_t)io->block_size);
            return 0;
        }
    }

    int32_t bs = io->block_size;
    if (io->read_buf_lba >= 0 && io->read_buf_bytes >= bs) {
        int64_t r_start = io->read_buf_lba;
        int64_t r_end = r_start + (io->read_buf_bytes / bs);
        if (rel_lba >= r_start && rel_lba < r_end) {
            size_t off = (size_t)(rel_lba - r_start) * (size_t)bs;
            memcpy(out, io->read_buf + off, (size_t)bs);
            return 0;
        }
    }

    int64_t max_blocks = io->read_buf_cap / bs;
    int64_t remaining = io->sector_count - rel_lba;
    if (remaining <= 0) {
        wb_set_err(io, "Read past end of NTFS partition.");
        errno = EIO;
        return -1;
    }
    int32_t to_read = (int32_t)(remaining < max_blocks ? remaining : max_blocks);
    if (wb_raw_read_sectors(io, rel_lba, to_read, io->read_buf) != 0) {
        io->read_buf_lba = -1;
        io->read_buf_bytes = 0;
        return -1;
    }
    io->read_buf_lba = rel_lba;
    io->read_buf_bytes = to_read * bs;
    memcpy(out, io->read_buf, (size_t)bs);
    return 0;
}

static int wb_buffered_write_sectors(WinBootIoContext *io, int64_t rel_lba, int32_t blocks, const uint8_t *data) {
    if (rel_lba < 0 || rel_lba + blocks > io->sector_count) {
        wb_set_err(io, "Write past end of NTFS partition.");
        errno = EIO;
        return -1;
    }
    if (io->read_only) {
        wb_set_err(io, "Attempted write on read-only NTFS handle.");
        errno = EROFS;
        return -1;
    }

    int32_t bs = io->block_size;
    int32_t max_buf_blocks = io->write_buf_cap / bs;
    int32_t done = 0;

    while (done < blocks) {
        int64_t cur_lba = rel_lba + done;
        int32_t remaining = blocks - done;
        const uint8_t *src = data + ((size_t)done * (size_t)bs);

        /* Direct-write full 64 KB chunks if buffer is empty */
        if (io->write_buf_bytes == 0 && remaining >= max_buf_blocks) {
            if (!io->write_blocks || io->write_blocks(
                    io->user_ctx,
                    io->partition_start_lba + cur_lba,
                    max_buf_blocks,
                    src) != 0) {
                wb_set_err(io, "Failed to write 64 KB block batch to USB drive.");
                errno = EIO;
                return -1;
            }
            wb_invalidate_read_cache_overlap(io, cur_lba, max_buf_blocks);
            done += max_buf_blocks;
            continue;
        }

        /* Merge into write_buf if contiguous (or empty) and fits */
        int32_t buf_blocks = io->write_buf_bytes / bs;
        if (buf_blocks > 0 && cur_lba != io->write_buf_lba + buf_blocks) {
            /* Also support overwriting in-place inside write_buf */
            if (cur_lba >= io->write_buf_lba && cur_lba < io->write_buf_lba + buf_blocks) {
                int32_t overlap = (int32_t)(io->write_buf_lba + buf_blocks - cur_lba);
                if (overlap > remaining) overlap = remaining;
                size_t dst_off = (size_t)(cur_lba - io->write_buf_lba) * (size_t)bs;
                memcpy(io->write_buf + dst_off, src, (size_t)overlap * (size_t)bs);
                wb_invalidate_read_cache_overlap(io, cur_lba, overlap);
                done += overlap;
                continue;
            }
            if (wb_io_flush(io) != 0) return -1;
            buf_blocks = 0;
        }

        if (buf_blocks == 0) {
            io->write_buf_lba = cur_lba;
        }
        int32_t space_blocks = max_buf_blocks - buf_blocks;
        int32_t copy_blocks = remaining < space_blocks ? remaining : space_blocks;
        memcpy(io->write_buf + ((size_t)buf_blocks * (size_t)bs), src, (size_t)copy_blocks * (size_t)bs);
        io->write_buf_bytes += copy_blocks * bs;
        wb_invalidate_read_cache_overlap(io, cur_lba, copy_blocks);
        done += copy_blocks;

        if (io->write_buf_bytes >= io->write_buf_cap) {
            if (wb_io_flush(io) != 0) return -1;
        }
    }
    return 0;
}

static WinBootIoContext *dev_io(struct ntfs_device *dev) {
    if (dev && dev->d_private) return (WinBootIoContext *)dev->d_private;
    return tls_active_io;
}

static int wb_dev_open(struct ntfs_device *dev, int flags) {
    WinBootIoContext *io = dev_io(dev);
    if (!io) {
        errno = ENODEV;
        return -1;
    }
    dev->d_private = io;
    io->is_open = 1;
    io->position = 0;
    if ((flags & O_RDWR) || (flags & O_WRONLY)) {
        if (io->read_only) {
            errno = EROFS;
            return -1;
        }
        NDevClearReadOnly(dev);
    } else {
        NDevSetReadOnly(dev);
    }
    NDevSetOpen(dev);
    return 0;
}

static int wb_dev_close(struct ntfs_device *dev) {
    WinBootIoContext *io = dev_io(dev);
    if (!io) return 0;
    int rc = wb_io_flush(io);
    io->is_open = 0;
    NDevClearOpen(dev);
    return rc;
}

static s64 wb_dev_seek(struct ntfs_device *dev, s64 offset, int whence) {
    WinBootIoContext *io = dev_io(dev);
    if (!io) {
        errno = ENODEV;
        return -1;
    }
    s64 total_bytes = (s64)io->sector_count * (s64)io->block_size;
    s64 next = io->position;
    switch (whence) {
        case SEEK_SET: next = offset; break;
        case SEEK_CUR: next = io->position + offset; break;
        case SEEK_END: next = total_bytes + offset; break;
        default:
            errno = EINVAL;
            return -1;
    }
    if (next < 0) {
        errno = EINVAL;
        return -1;
    }
    io->position = next;
    return next;
}

static s64 wb_dev_pread(struct ntfs_device *dev, void *buf, s64 count, s64 offset) {
    WinBootIoContext *io = dev_io(dev);
    if (!io || !buf || count < 0 || offset < 0) {
        errno = EINVAL;
        return -1;
    }
    if (count == 0) return 0;
    s64 total_bytes = (s64)io->sector_count * (s64)io->block_size;
    if (offset >= total_bytes) return 0;
    if (offset + count > total_bytes) count = total_bytes - offset;

    int32_t bs = io->block_size;
    uint8_t *dst = (uint8_t *)buf;
    s64 done = 0;

    /* Leading partial sector */
    s64 lead_off = offset % bs;
    if (lead_off != 0) {
        uint8_t sec[4096];
        uint8_t *sbuf = (bs <= (int32_t)sizeof(sec)) ? sec : (uint8_t *)malloc((size_t)bs);
        if (!sbuf) { errno = ENOMEM; return -1; }
        if (wb_read_single_sector_cached(io, offset / bs, sbuf) != 0) {
            if (sbuf != sec) free(sbuf);
            return -1;
        }
        s64 take = bs - lead_off;
        if (take > count) take = count;
        memcpy(dst, sbuf + lead_off, (size_t)take);
        if (sbuf != sec) free(sbuf);
        done += take;
    }

    /* Whole aligned sectors */
    s64 aligned_bytes = ((count - done) / bs) * bs;
    if (aligned_bytes > 0) {
        int64_t lba = (offset + done) / bs;
        int32_t blocks = (int32_t)(aligned_bytes / bs);
        if (blocks == 1) {
            if (wb_read_single_sector_cached(io, lba, dst + done) != 0) return -1;
        } else {
            if (wb_raw_read_sectors(io, lba, blocks, dst + done) != 0) return -1;
        }
        done += aligned_bytes;
    }

    /* Trailing partial sector */
    s64 rem = count - done;
    if (rem > 0) {
        uint8_t sec[4096];
        uint8_t *sbuf = (bs <= (int32_t)sizeof(sec)) ? sec : (uint8_t *)malloc((size_t)bs);
        if (!sbuf) { errno = ENOMEM; return -1; }
        if (wb_read_single_sector_cached(io, (offset + done) / bs, sbuf) != 0) {
            if (sbuf != sec) free(sbuf);
            return -1;
        }
        memcpy(dst + done, sbuf, (size_t)rem);
        if (sbuf != sec) free(sbuf);
        done += rem;
    }

    return done;
}

static s64 wb_dev_pwrite(struct ntfs_device *dev, const void *buf, s64 count, s64 offset) {
    WinBootIoContext *io = dev_io(dev);
    if (!io || !buf || count < 0 || offset < 0) {
        errno = EINVAL;
        return -1;
    }
    if (count == 0) return 0;
    s64 total_bytes = (s64)io->sector_count * (s64)io->block_size;
    if (offset >= total_bytes || offset + count > total_bytes) {
        wb_set_err(io, "Write exceeds NTFS partition bounds.");
        errno = ENOSPC;
        return -1;
    }

    int32_t bs = io->block_size;
    const uint8_t *src = (const uint8_t *)buf;
    s64 done = 0;

    /* Leading partial sector (read-modify-write) */
    s64 lead_off = offset % bs;
    if (lead_off != 0) {
        uint8_t sec[4096];
        uint8_t *sbuf = (bs <= (int32_t)sizeof(sec)) ? sec : (uint8_t *)malloc((size_t)bs);
        if (!sbuf) { errno = ENOMEM; return -1; }
        int64_t lba = offset / bs;
        if (wb_read_single_sector_cached(io, lba, sbuf) != 0) {
            if (sbuf != sec) free(sbuf);
            return -1;
        }
        s64 put = bs - lead_off;
        if (put > count) put = count;
        memcpy(sbuf + lead_off, src, (size_t)put);
        if (wb_buffered_write_sectors(io, lba, 1, sbuf) != 0) {
            if (sbuf != sec) free(sbuf);
            return -1;
        }
        if (sbuf != sec) free(sbuf);
        done += put;
    }

    /* Whole aligned sectors */
    s64 aligned_bytes = ((count - done) / bs) * bs;
    if (aligned_bytes > 0) {
        int64_t lba = (offset + done) / bs;
        int32_t blocks = (int32_t)(aligned_bytes / bs);
        if (wb_buffered_write_sectors(io, lba, blocks, src + done) != 0) return -1;
        done += aligned_bytes;
    }

    /* Trailing partial sector (read-modify-write) */
    s64 rem = count - done;
    if (rem > 0) {
        uint8_t sec[4096];
        uint8_t *sbuf = (bs <= (int32_t)sizeof(sec)) ? sec : (uint8_t *)malloc((size_t)bs);
        if (!sbuf) { errno = ENOMEM; return -1; }
        int64_t lba = (offset + done) / bs;
        if (wb_read_single_sector_cached(io, lba, sbuf) != 0) {
            if (sbuf != sec) free(sbuf);
            return -1;
        }
        memcpy(sbuf, src + done, (size_t)rem);
        if (wb_buffered_write_sectors(io, lba, 1, sbuf) != 0) {
            if (sbuf != sec) free(sbuf);
            return -1;
        }
        if (sbuf != sec) free(sbuf);
        done += rem;
    }

    return done;
}

static s64 wb_dev_read(struct ntfs_device *dev, void *buf, s64 count) {
    WinBootIoContext *io = dev_io(dev);
    if (!io) { errno = ENODEV; return -1; }
    s64 r = wb_dev_pread(dev, buf, count, io->position);
    if (r > 0) io->position += r;
    return r;
}

static s64 wb_dev_write(struct ntfs_device *dev, const void *buf, s64 count) {
    WinBootIoContext *io = dev_io(dev);
    if (!io) { errno = ENODEV; return -1; }
    s64 w = wb_dev_pwrite(dev, buf, count, io->position);
    if (w > 0) io->position += w;
    return w;
}

static int wb_dev_sync(struct ntfs_device *dev) {
    WinBootIoContext *io = dev_io(dev);
    if (!io) return 0;
    return wb_io_flush(io);
}

static int wb_dev_stat(struct ntfs_device *dev, struct stat *buf) {
    WinBootIoContext *io = dev_io(dev);
    if (!io || !buf) {
        errno = EINVAL;
        return -1;
    }
    memset(buf, 0, sizeof(*buf));
    buf->st_mode = S_IFREG | 0600;
    buf->st_size = (off_t)((int64_t)io->sector_count * (int64_t)io->block_size);
    buf->st_blksize = io->block_size;
    buf->st_blocks = io->sector_count * (io->block_size / 512);
    return 0;
}

static int wb_dev_ioctl(struct ntfs_device *dev, unsigned long request, void *argp) {
    WinBootIoContext *io = dev_io(dev);
    if (!io || !argp) {
        errno = EINVAL;
        return -1;
    }
#ifdef BLKGETSIZE64
    if (request == BLKGETSIZE64) {
        *(uint64_t *)argp = (uint64_t)io->sector_count * (uint64_t)io->block_size;
        return 0;
    }
#endif
#ifdef BLKGETSIZE
    if (request == BLKGETSIZE) {
        *(unsigned long *)argp = (unsigned long)((uint64_t)io->sector_count * ((uint64_t)io->block_size / 512ULL));
        return 0;
    }
#endif
#ifdef BLKSSZGET
    if (request == BLKSSZGET) {
        *(int *)argp = (int)io->block_size;
        return 0;
    }
#endif
#ifdef HDIO_GETGEO
    if (request == HDIO_GETGEO) {
        struct hd_geometry *geo = (struct hd_geometry *)argp;
        geo->heads = 255;
        geo->sectors = 63;
        geo->cylinders = (unsigned short)(io->sector_count / (255L * 63L));
        geo->start = (unsigned long)io->partition_start_lba;
        return 0;
    }
#endif
    errno = ENOTTY;
    return -1;
}

struct ntfs_device_operations ntfs_device_default_io_ops = {
    .open = wb_dev_open,
    .close = wb_dev_close,
    .seek = wb_dev_seek,
    .read = wb_dev_read,
    .write = wb_dev_write,
    .pread = wb_dev_pread,
    .pwrite = wb_dev_pwrite,
    .sync = wb_dev_sync,
    .stat = wb_dev_stat,
    .ioctl = wb_dev_ioctl,
};
