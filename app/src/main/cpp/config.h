#ifndef WINBOOT_NTFS_CONFIG_H
#define WINBOOT_NTFS_CONFIG_H

#define PACKAGE "ntfs-3g"
#define PACKAGE_NAME "ntfs-3g"
#define PACKAGE_STRING "ntfs-3g 2022.10.3"
#define PACKAGE_TARNAME "ntfs-3g"
#define PACKAGE_URL "https://github.com/tuxera/ntfs-3g"
#define PACKAGE_VERSION "2022.10.3"
#define VERSION "2022.10.3"

#define HAVE_CTYPE_H 1
#define HAVE_ENDIAN_H 1
#define HAVE_ERRNO_H 1
#define HAVE_FCNTL_H 1
#define HAVE_FFS 1
#define HAVE_GETOPT_H 1
#define HAVE_GETTIMEOFDAY 1
#define HAVE_INTTYPES_H 1
#define HAVE_LIBGEN_H 1
#define HAVE_LIMITS_H 1
#define HAVE_LOCALE_H 1
#define HAVE_MBSINIT 1
#define HAVE_REALPATH 1
#define HAVE_STDARG_H 1
#define HAVE_STDDEF_H 1
#define HAVE_STDINT_H 1
#define HAVE_STDIO_H 1
#define HAVE_STDLIB_H 1
#define HAVE_CLOCK_GETTIME 1
#define HAVE_STRING_H 1
#define HAVE_STRSEP 1
#define HAVE_SYS_IOCTL_H 1
#define HAVE_SYS_PARAM_H 1
#define HAVE_SYS_STAT_H 1
#define HAVE_SYS_SYSMACROS_H 1
#define MAJOR_IN_SYSMACROS 1
#define HAVE_SYS_TYPES_H 1
#define HAVE_TIME_H 1
#define HAVE_UNISTD_H 1
#define HAVE_WCHAR_H 1

#if defined(__linux__)
#define HAVE_BYTESWAP_H 1
#define HAVE_LINUX_FS_H 1
#define HAVE_LINUX_HDREG_H 1
#define HAVE_LINUX_MAJOR_H 1
#define HAVE_SYS_MOUNT_H 1
#endif

#if !defined(__LP64__) && !defined(_LP64)
#ifndef _FILE_OFFSET_BITS
#define _FILE_OFFSET_BITS 64
#endif
#endif

/* We supply our own ntfs_device_default_io_ops via winboot_usb_io.c */
#undef NO_NTFS_DEVICE_DEFAULT_IO_OPS

/* Android Bionic & Linux host targets are little-endian */
#if defined(__BYTE_ORDER__) && defined(__ORDER_BIG_ENDIAN__) && __BYTE_ORDER__ == __ORDER_BIG_ENDIAN__
#define WORDS_BIGENDIAN 1
#endif

#ifndef _GNU_SOURCE
#define _GNU_SOURCE 1
#endif

/* Enable clean fallback for mkntfs without external libuuid */
#undef ENABLE_UUID

#endif /* WINBOOT_NTFS_CONFIG_H */
