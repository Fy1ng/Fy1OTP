package desktop

import (
	"bytes"
	"image"
	"image/color"
	"image/png"
	"math"
)

// TrayIconPNG generates a crisp 64x64 rounded-square monochrome/accent shield PNG icon at startup
// so desktop binaries need zero external asset files on disk.
func TrayIconPNG() []byte {
	const size = 64
	img := image.NewNRGBA(image.Rect(0, 0, size, size))

	bg := color.NRGBA{R: 15, G: 23, B: 42, A: 255}     // deep slate #0F172A
	accent := color.NRGBA{R: 56, G: 189, B: 248, A: 255} // crisp cyan #38BDF8
	fg := color.NRGBA{R: 248, G: 250, B: 252, A: 255}    // clean white

	// Draw rounded square background (radius 14)
	r := 14.0
	for y := 0; y < size; y++ {
		for x := 0; x < size; x++ {
			if insideRoundedRect(float64(x), float64(y), 2, 2, size-2, size-2, r) {
				img.SetNRGBA(x, y, bg)
			}
		}
	}

	// Draw minimalist geometric keyhole / OTP ring emblem
	cx, cy := 32.0, 28.0
	for y := 0; y < size; y++ {
		for x := 0; x < size; x++ {
			dx, dy := float64(x)-cx, float64(y)-cy
			dist := math.Hypot(dx, dy)
			if dist >= 10.5 && dist <= 16.0 {
				img.SetNRGBA(x, y, accent)
			}
			if dist <= 5.5 {
				img.SetNRGBA(x, y, fg)
			}
		}
	}
	// Draw clean vertical bar beneath ring (key / verification stem)
	for y := 34; y <= 49; y++ {
		for x := 29; x <= 35; x++ {
			img.SetNRGBA(x, y, fg)
		}
	}
	// Small horizontal tooth on key stem
	for y := 43; y <= 47; y++ {
		for x := 35; x <= 42; x++ {
			img.SetNRGBA(x, y, accent)
		}
	}

	var buf bytes.Buffer
	_ = png.Encode(&buf, img)
	return buf.Bytes()
}

func insideRoundedRect(x, y, x0, y0, x1, y1, r float64) bool {
	if x < x0 || x > x1 || y < y0 || y > y1 {
		return false
	}
	if x >= x0+r && x <= x1-r {
		return true
	}
	if y >= y0+r && y <= y1-r {
		return true
	}
	cx := x0 + r
	if x > x1-r {
		cx = x1 - r
	}
	cy := y0 + r
	if y > y1-r {
		cy = y1 - r
	}
	return math.Hypot(x-cx, y-cy) <= r
}
