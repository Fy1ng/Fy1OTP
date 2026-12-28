package desktop

import (
	"bytes"
	"image/png"
	"testing"
)

func TestEmbeddedBrandIconsDecodeWithExpectedDimensions(t *testing.T) {
	cases := []struct {
		name string
		data []byte
		want int
	}{
		{name: "AppIconPNG", data: AppIconPNG(), want: 256},
		{name: "TrayIconPNG", data: TrayIconPNG(), want: 64},
		{name: "TrayTemplateIconPNG", data: TrayTemplateIconPNG(), want: 64},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if len(tc.data) == 0 {
				t.Fatalf("%s returned empty bytes", tc.name)
			}
			cfg, err := png.DecodeConfig(bytes.NewReader(tc.data))
			if err != nil {
				t.Fatalf("%s invalid PNG: %v", tc.name, err)
			}
			if cfg.Width != tc.want || cfg.Height != tc.want {
				t.Fatalf("%s dimensions = %dx%d, want %dx%d", tc.name, cfg.Width, cfg.Height, tc.want, tc.want)
			}
		})
	}
}
