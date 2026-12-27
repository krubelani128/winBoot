cmake_minimum_required(VERSION 3.18.1)
project(winboot_ntfs C)

set(NTFS3G_DIR ${CMAKE_CURRENT_SOURCE_DIR}/third_party/ntfs-3g)

set(LIBNTFS_SOURCES
    ${NTFS3G_DIR}/libntfs-3g/acls.c
    ${NTFS3G_DIR}/libntfs-3g/attrib.c
    ${NTFS3G_DIR}/libntfs-3g/attrlist.c
    ${NTFS3G_DIR}/libntfs-3g/bitmap.c
    ${NTFS3G_DIR}/libntfs-3g/bootsect.c
    ${NTFS3G_DIR}/libntfs-3g/cache.c
    ${NTFS3G_DIR}/libntfs-3g/collate.c
    ${NTFS3G_DIR}/libntfs-3g/compat.c
    ${NTFS3G_DIR}/libntfs-3g/compress.c
    ${NTFS3G_DIR}/libntfs-3g/debug.c
    ${NTFS3G_DIR}/libntfs-3g/device.c
    ${NTFS3G_DIR}/libntfs-3g/dir.c
    ${NTFS3G_DIR}/libntfs-3g/ea.c
    ${NTFS3G_DIR}/libntfs-3g/efs.c
    ${NTFS3G_DIR}/libntfs-3g/index.c
    ${NTFS3G_DIR}/libntfs-3g/inode.c
    ${NTFS3G_DIR}/libntfs-3g/ioctl.c
    ${NTFS3G_DIR}/libntfs-3g/lcnalloc.c
    ${NTFS3G_DIR}/libntfs-3g/logfile.c
    ${NTFS3G_DIR}/libntfs-3g/logging.c
    ${NTFS3G_DIR}/libntfs-3g/mft.c
    ${NTFS3G_DIR}/libntfs-3g/misc.c
    ${NTFS3G_DIR}/libntfs-3g/mst.c
    ${NTFS3G_DIR}/libntfs-3g/object_id.c
    ${NTFS3G_DIR}/libntfs-3g/realpath.c
    ${NTFS3G_DIR}/libntfs-3g/reparse.c
    ${NTFS3G_DIR}/libntfs-3g/runlist.c
    ${NTFS3G_DIR}/libntfs-3g/security.c
    ${NTFS3G_DIR}/libntfs-3g/unistr.c
    ${NTFS3G_DIR}/libntfs-3g/volume.c
    ${NTFS3G_DIR}/libntfs-3g/xattrs.c
)

add_library(winboot_mkntfs STATIC
    ${NTFS3G_DIR}/ntfsprogs/mkntfs.c
    ${NTFS3G_DIR}/ntfsprogs/attrdef.c
    ${NTFS3G_DIR}/ntfsprogs/boot.c
    ${NTFS3G_DIR}/ntfsprogs/sd.c
    ${NTFS3G_DIR}/ntfsprogs/utils.c
)
target_compile_definitions(winboot_mkntfs PRIVATE
    HAVE_CONFIG_H=1
    _FILE_OFFSET_BITS=64
    main=mkntfs_main
)
target_include_directories(winboot_mkntfs PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${NTFS3G_DIR}/include/ntfs-3g
    ${NTFS3G_DIR}/ntfsprogs
)
target_compile_options(winboot_mkntfs PRIVATE -O2 -Wno-unused-parameter -Wno-sign-compare -Wno-deprecated-declarations)

add_library(winboot_ntfs SHARED
    ${LIBNTFS_SOURCES}
    winboot_usb_io.c
    winboot_ntfs_core.c
    ntfs_jni.c
)
target_compile_definitions(winboot_ntfs PRIVATE
    HAVE_CONFIG_H=1
    _FILE_OFFSET_BITS=64
)
target_include_directories(winboot_ntfs PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${NTFS3G_DIR}/include/ntfs-3g
    ${NTFS3G_DIR}/ntfsprogs
)
target_compile_options(winboot_ntfs PRIVATE -O2 -Wno-unused-parameter -Wno-sign-compare -Wno-deprecated-declarations)

find_library(log-lib log)
target_link_libraries(winboot_ntfs
    winboot_mkntfs
    ${log-lib}
)
