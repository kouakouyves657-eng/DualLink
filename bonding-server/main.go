package main

import (
	"crypto/subtle"
	"encoding/binary"
	"io"
	"log"
	"net"
	"os"
	"sync"
	"time"
)

// Lightweight multi-path TCP/UDP bonding relay server.
// Each client connection from Wi-Fi or 4G/5G authenticates with the shared key
// and sends: [2 bytes keyLen][key][1 byte cmd: 0x01=TCP][2 bytes hostLen][host][2 bytes port].
// All outbound traffic exits from this single VPS public IP.
func main() {
	addr := getenv("BONDING_LISTEN", ":9443")
	authKey := getenv("BONDING_AUTH_KEY", "change-me-in-production")

	ln, err := net.Listen("tcp", addr)
	if err != nil {
		log.Fatalf("listen failed on %s: %v", addr, err)
	}
	log.Printf("DualLink bonding-server listening on %s", addr)

	for {
		conn, err := ln.Accept()
		if err != nil {
			log.Printf("accept error: %v", err)
			continue
		}
		go handleClient(conn, authKey)
	}
}

func handleClient(client net.Conn, expectedKey string) {
	defer client.Close()
	_ = client.SetDeadline(time.Now().Add(10 * time.Second))

	var keyLen uint16
	if err := binary.Read(client, binary.BigEndian, &keyLen); err != nil || keyLen > 256 {
		return
	}
	keyBuf := make([]byte, keyLen)
	if _, err := io.ReadFull(client, keyBuf); err != nil {
		return
	}
	if subtle.ConstantTimeCompare(keyBuf, []byte(expectedKey)) != 1 {
		_, _ = client.Write([]byte{0x02}) // Unauthorized
		return
	}

	cmdBuf := make([]byte, 1)
	if _, err := io.ReadFull(client, cmdBuf); err != nil {
		return
	}
	if cmdBuf[0] != 0x01 {
		_, _ = client.Write([]byte{0x03}) // Unsupported command
		return
	}

	var hostLen uint16
	if err := binary.Read(client, binary.BigEndian, &hostLen); err != nil || hostLen == 0 || hostLen > 512 {
		return
	}
	hostBuf := make([]byte, hostLen)
	if _, err := io.ReadFull(client, hostBuf); err != nil {
		return
	}
	var port uint16
	if err := binary.Read(client, binary.BigEndian, &port); err != nil {
		return
	}

	target := net.JoinHostPort(string(hostBuf), itoa(int(port)))
	remote, err := net.DialTimeout("tcp", target, 8*time.Second)
	if err != nil {
		_, _ = client.Write([]byte{0x05}) // Dial failed
		return
	}
	defer remote.Close()

	_ = client.SetDeadline(time.Time{})
	_, _ = client.Write([]byte{0x00}) // OK

	var wg sync.WaitGroup
	wg.Add(2)
	go func() {
		defer wg.Done()
		_, _ = io.Copy(remote, client)
	}()
	go func() {
		defer wg.Done()
		_, _ = io.Copy(client, remote)
	}()
	wg.Wait()
}

func getenv(k, fallback string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return fallback
}

func itoa(n int) string {
	if n == 0 {
		return "0"
	}
	var b [12]byte
	i := len(b)
	for n > 0 {
		i--
		b[i] = byte('0' + n%10)
		n /= 10
	}
	return string(b[i:])
}
