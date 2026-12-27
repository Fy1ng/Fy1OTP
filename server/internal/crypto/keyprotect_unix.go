//go:build !windows

package crypto

import (
	"bytes"
	"encoding/base64"
	"errors"
	"strings"
)

var unixPrefix = []byte("FY1RAW1:")

func protectKeyBlob(rawKey []byte) ([]byte, error) {
	enc := base64.StdEncoding.EncodeToString(rawKey)
	return append(append([]byte{}, unixPrefix...), []byte(enc)...), nil
}

func unprotectKeyBlob(blob []byte) ([]byte, error) {
	trimmed := bytes.TrimSpace(blob)
	if !bytes.HasPrefix(trimmed, unixPrefix) {
		return nil, errors.New("unexpected master key format")
	}
	enc := strings.TrimSpace(string(trimmed[len(unixPrefix):]))
	return base64.StdEncoding.DecodeString(enc)
}
