package org.zooway.common.access;

import java.net.InetAddress;
import java.net.UnknownHostException;

/** Numeric IPv4/IPv6 peer address or network. Hostnames and scoped addresses have no role in a key policy. */
public final class IpNetwork {
    private final byte[] network;
    private final int prefix;

    private IpNetwork(byte[] network, int prefix) {
        this.network = network;
        this.prefix = prefix;
    }

    public static IpNetwork parse(String value) {
        if (value == null) throw new IllegalArgumentException("Missing IP network");
        int slash = value.indexOf('/');
        byte[] address = literal(slash < 0 ? value : value.substring(0, slash));
        if (address == null) throw new IllegalArgumentException("Invalid IP network");
        int bits = address.length * 8;
        int prefix = bits;
        if (slash >= 0) {
            String length = value.substring(slash + 1);
            if (length.isEmpty() || length.length() > 3 || !length.chars().allMatch(c -> c >= '0' && c <= '9'))
                throw new IllegalArgumentException("Invalid CIDR prefix");
            prefix = Integer.parseInt(length);
            if (address.length == 4 && value.substring(0, slash).indexOf(':') >= 0) {
                if (prefix < 96) throw new IllegalArgumentException("Mapped IPv4 prefix must cover the IPv4 marker");
                prefix -= 96;
            }
            if (prefix > bits) throw new IllegalArgumentException("Invalid CIDR prefix");
        }
        return new IpNetwork(address, prefix);
    }

    public static byte[] literal(String value) {
        if (value.isEmpty() || value.length() > 45) return null;
        if (value.indexOf(':') >= 0) {
            for (char c : value.toCharArray())
                if (!(c == ':' || c == '.' || c >= '0' && c <= '9' || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F')) return null;
            try { return InetAddress.getByName(value).getAddress(); }
            catch (UnknownHostException malformed) { return null; }
        }
        byte[] ip = new byte[4];
        int pos = 0, start = 0, octet = 0;
        for (int i = 0; i <= value.length(); i++) {
            char c = i == value.length() ? '.' : value.charAt(i);
            if (c == '.') {
                if (i == start || pos == 4 || i-start > 1 && value.charAt(start) == '0') return null;
                ip[pos++] = (byte) octet;
                start = i+1;
                octet = 0;
            } else {
                if (c < '0' || c > '9' || i-start >= 3) return null;
                octet = octet*10+c-'0';
                if (octet > 255) return null;
            }
        }
        return pos == 4 ? ip : null;
    }

    public boolean contains(byte[] ip) {
        if (ip == null || ip.length != network.length) return false;
        for (int bit = 0; bit < prefix; bit += 8) {
            int mask = 0xff << Math.max(0, 8 - (prefix-bit));
            if (((ip[bit/8] ^ network[bit/8]) & mask) != 0) return false;
        }
        return true;
    }
}
