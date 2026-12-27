//go:build windows

package crypto

import (
	"bytes"
	"errors"
	"unsafe"

	"golang.org/x/sys/windows"
)

var dpapiPrefix = []byte("FY1DPAPI1:")

func protectKeyBlob(rawKey []byte) ([]byte, error) {
	in := windows.DataBlob{
		Size: uint32(len(rawKey)),
		Data: &rawKey[0],
	}
	var out windows.DataBlob
	if err := windows.CryptProtectData(&in, nil, nil, 0, nil, windows.CRYPTPROTECT_UI_FORBIDDEN, &out); err != nil {
		return nil, err
	}
	defer windows.LocalFree(windows.Handle(unsafe.Pointer(out.Data)))
	protected := unsafe.Slice(out.Data, out.Size)
	res := make([]byte, len(dpapiPrefix)+len(protected))
	copy(res, dpapiPrefix)
	copy(res[len(dpapiPrefix):], protected)
	return res, nil
}

func unprotectKeyBlob(blob []byte) ([]byte, error) {
	if !bytes.HasPrefix(blob, dpapiPrefix) {
		return nil, errors.New("unexpected master key format on Windows")
	}
	payload := blob[len(dpapiPrefix):]
	if len(payload) == 0 {
		return nil, errors.New("empty DPAPI key payload")
	}
	in := windows.DataBlob{
		Size: uint32(len(payload)),
		Data: &payload[0],
	}
	var out windows.DataBlob
	if err := windows.CryptUnprotectData(&in, nil, nil, 0, nil, windows.CRYPTPROTECT_UI_FORBIDDEN, &out); err != nil {
		return nil, err
	}
	defer windows.LocalFree(windows.Handle(unsafe.Pointer(out.Data)))
	plain := unsafe.Slice(out.Data, out.Size)
	res := make([]byte, len(plain))
	copy(res, plain)
	return res, nil
}
