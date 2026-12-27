package mail

import (
	"fmt"

	"github.com/emersion/go-sasl"
)

// xoauth2Client implements SASL XOAUTH2 used by Microsoft Outlook/M365 and Google Gmail IMAP.
type xoauth2Client struct {
	username string
	token    string
	sent     bool
}

func newXOAuth2Client(username, accessToken string) sasl.Client {
	return &xoauth2Client{username: username, token: accessToken}
}

func (c *xoauth2Client) Start() (mech string, ir []byte, err error) {
	c.sent = true
	ir = []byte(fmt.Sprintf("user=%s\x01auth=Bearer %s\x01\x01", c.username, c.token))
	return "XOAUTH2", ir, nil
}

func (c *xoauth2Client) Next(challenge []byte) ([]byte, error) {
	// Per XOAUTH2 spec, an empty response acknowledges an error challenge so the server returns tagged NO.
	if c.sent {
		return []byte{}, nil
	}
	return nil, sasl.ErrUnexpectedServerChallenge
}
