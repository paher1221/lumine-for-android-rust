package mobile

import "fmt"

// fdsanOwnerTypeName decodes the owner type stored in the high byte of an
// fdsan tag. Values mirror bionic's android_fdsan_owner_type.
func fdsanOwnerTypeName(tag uint64) string {
	switch byte(tag >> 56) {
	case 1:
		return "file"
	case 2:
		return "dir"
	case 3:
		return "unique_fd"
	case 4:
		return "sqlite"
	case 5:
		return "FileInputStream"
	case 6:
		return "FileOutputStream"
	case 7:
		return "RandomAccessFile"
	case 8:
		return "ParcelFileDescriptor"
	case 9:
		return "ART_FdFile"
	case 10:
		return "DatagramSocketImpl"
	case 11:
		return "SocketImpl"
	case 12:
		return "ZipArchive"
	case 13:
		return "native_handle"
	case 14:
		return "Parcel"
	case 255:
		return "generic_java"
	default:
		return fmt.Sprintf("unknown_%d", byte(tag>>56))
	}
}
