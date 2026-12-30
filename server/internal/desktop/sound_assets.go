package desktop

import (
	_ "embed"
	"encoding/binary"
	"errors"
	"fmt"
)

//go:embed assets/chime_o3.wav
var chimeO3WAV []byte

// ChimeO3WAVBytes returns the embedded CC0 Zulip Chime PCM WAV bytes (read-only).
func ChimeO3WAVBytes() []byte {
	return chimeO3WAV
}

// WAVPCMInfo holds parsed PCM metadata and raw sample payload extracted from a RIFF WAVE stream.
type WAVPCMInfo struct {
	SampleRate    int
	Channels      int
	BitsPerSample int
	PCM           []byte
}

// parseWAVPCM walks RIFF WAVE chunks properly (handling arbitrary metadata chunks such as LIST/INFO)
// and extracts uncompressed PCM audio parameters and the exact "data" payload slice.
func parseWAVPCM(wav []byte) (WAVPCMInfo, error) {
	if len(wav) < 12 || string(wav[0:4]) != "RIFF" || string(wav[8:12]) != "WAVE" {
		return WAVPCMInfo{}, errors.New("invalid RIFF WAVE header")
	}

	var (
		info    WAVPCMInfo
		haveFmt bool
		haveDat bool
	)

	offset := 12
	for offset+8 <= len(wav) {
		chunkID := string(wav[offset : offset+4])
		chunkSize := int(binary.LittleEndian.Uint32(wav[offset+4 : offset+8]))
		dataStart := offset + 8
		if chunkSize < 0 || dataStart+chunkSize > len(wav) {
			return WAVPCMInfo{}, fmt.Errorf("truncated WAV chunk %q", chunkID)
		}
		chunkData := wav[dataStart : dataStart+chunkSize]

		switch chunkID {
		case "fmt ":
			if len(chunkData) < 16 {
				return WAVPCMInfo{}, errors.New("short WAV fmt chunk")
			}
			audioFormat := binary.LittleEndian.Uint16(chunkData[0:2])
			if audioFormat != 1 {
				return WAVPCMInfo{}, fmt.Errorf("unsupported WAV audio format %d (expected PCM=1)", audioFormat)
			}
			info.Channels = int(binary.LittleEndian.Uint16(chunkData[2:4]))
			info.SampleRate = int(binary.LittleEndian.Uint32(chunkData[4:8]))
			info.BitsPerSample = int(binary.LittleEndian.Uint16(chunkData[14:16]))
			haveFmt = true
		case "data":
			info.PCM = chunkData
			haveDat = true
		}

		if haveFmt && haveDat {
			break
		}
		// RIFF chunks are word-aligned (odd chunk sizes have 1 padding byte).
		offset = dataStart + chunkSize + (chunkSize & 1)
	}

	if !haveFmt || !haveDat || len(info.PCM) == 0 || info.SampleRate <= 0 || info.Channels <= 0 {
		return WAVPCMInfo{}, errors.New("incomplete WAV PCM stream")
	}
	return info, nil
}
