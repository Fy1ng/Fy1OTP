package mail

import (
	"bytes"
	"io"
	"mime"
	"strings"

	"github.com/emersion/go-message"
	"github.com/emersion/go-message/mail"
	"golang.org/x/text/encoding"
	"golang.org/x/text/encoding/charmap"
	"golang.org/x/text/encoding/htmlindex"
	"golang.org/x/text/encoding/ianaindex"
	"golang.org/x/text/encoding/japanese"
	"golang.org/x/text/encoding/korean"
	"golang.org/x/text/encoding/simplifiedchinese"
	"golang.org/x/text/encoding/traditionalchinese"
)

const (
	// MaxPartBytes caps text/HTML MIME part reads so huge emails/attachments cannot spike memory.
	MaxPartBytes = 512 * 1024
)

func init() {
	message.CharsetReader = charsetReader
}

// WordDecoder returns a mime.WordDecoder capable of decoding Chinese (GB2312/GBK/GB18030/Big5)
// and common international RFC 2047 email headers.
func WordDecoder() *mime.WordDecoder {
	return &mime.WordDecoder{
		CharsetReader: charsetReader,
	}
}

func charsetReader(charset string, input io.Reader) (io.Reader, error) {
	enc := lookupEncoding(charset)
	if enc == nil {
		// Fall back to raw bytes rather than failing OTP extraction on exotic charset labels.
		return input, nil
	}
	return enc.NewDecoder().Reader(input), nil
}

func lookupEncoding(name string) encoding.Encoding {
	n := strings.ToLower(strings.TrimSpace(strings.Trim(name, `"'`)))
	switch n {
	case "", "utf-8", "utf8", "us-ascii", "ascii":
		return nil
	case "gb18030", "gb_18030":
		return simplifiedchinese.GB18030
	case "gbk", "cp936", "ms936", "windows-936", "gb2312", "gb_2312", "gb_2312-80", "csgb2312", "hz-gb-2312":
		// GB18030 is a strict superset of GBK and GB2312 (handles Chinese edu/QQ mail quirks safely).
		return simplifiedchinese.GB18030
	case "big5", "big5-hkscs", "csbig5":
		return traditionalchinese.Big5
	case "shift_jis", "shift-jis", "sjis", "cp932":
		return japanese.ShiftJIS
	case "euc-jp", "eucjp":
		return japanese.EUCJP
	case "iso-2022-jp":
		return japanese.ISO2022JP
	case "euc-kr", "ks_c_5601-1987", "cp949":
		return korean.EUCKR
	case "windows-1252", "cp1252", "latin1", "iso-8859-1":
		return charmap.Windows1252
	}
	if enc, err := htmlindex.Get(n); err == nil && enc != nil {
		return enc
	}
	if enc, err := ianaindex.MIME.Encoding(n); err == nil && enc != nil {
		return enc
	}
	return nil
}

// ParsedEmail is the safe, bounded extraction view of a raw RFC 5322 email message.
type ParsedEmail struct {
	Subject    string
	FromAddr   string
	FromName   string
	TextBody   string
	HTMLBody   string
	MessageID  string
}

// ParseEmail parses headers and plain/HTML inline text parts from a raw MIME stream,
// skipping binary attachments and capping part sizes to MaxPartBytes.
func ParseEmail(raw []byte) (ParsedEmail, error) {
	mr, err := mail.CreateReader(bytes.NewReader(raw))
	if err != nil {
		// Some non-standard Chinese edu servers emit malformed MIME headers; fall back gracefully.
		return ParsedEmail{TextBody: string(raw[:min(len(raw), MaxPartBytes)])}, nil
	}
	defer mr.Close()

	var out ParsedEmail
	if subj, err := mr.Header.Subject(); err == nil {
		out.Subject = strings.TrimSpace(subj)
	}
	if froms, err := mr.Header.AddressList("From"); err == nil && len(froms) > 0 {
		out.FromAddr = strings.TrimSpace(froms[0].Address)
		out.FromName = strings.TrimSpace(froms[0].Name)
	}
	if mid, err := mr.Header.MessageID(); err == nil {
		out.MessageID = strings.TrimSpace(mid)
	}

	var textParts []string
	var htmlParts []string

	for {
		part, err := mr.NextPart()
		if err == io.EOF {
			break
		}
		if err != nil {
			// Preserve whatever parts we already decoded cleanly.
			break
		}

		switch h := part.Header.(type) {
		case *mail.InlineHeader:
			ct, _, err := h.ContentType()
			if err != nil {
				ct = "text/plain"
			}
			ct = strings.ToLower(strings.TrimSpace(ct))
			if ct != "text/plain" && ct != "text/html" {
				continue
			}
			b, err := io.ReadAll(io.LimitReader(part.Body, MaxPartBytes))
			if err != nil || len(b) == 0 {
				continue
			}
			if ct == "text/plain" {
				textParts = append(textParts, string(b))
			} else {
				htmlParts = append(htmlParts, string(b))
			}
		case *mail.AttachmentHeader:
			// Explicitly skip attachments (never read big binary blobs into memory).
			continue
		}
	}

	out.TextBody = strings.TrimSpace(strings.Join(textParts, "\n"))
	out.HTMLBody = strings.TrimSpace(strings.Join(htmlParts, "\n"))
	return out, nil
}
