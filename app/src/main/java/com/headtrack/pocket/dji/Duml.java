package com.headtrack.pocket.dji;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * DJI DUML 帧编解码。
 *
 * 线上格式（11 字节头 + payload + 2 字节 CRC16）：
 *
 *   0      0x55 魔术字
 *   1      length 低 8 位
 *   2      (length 高 2 位) | (version << 2)   version 固定 1
 *   3      CRC8（覆盖 0..2）
 *   4..5   target：sender(低) | receiver(高)，小端
 *   6..7   message id：大端，自增
 *   8      flags：0x40 请求 / 0xC0 响应 / 0x00 主动上报
 *   9      cmdSet
 *   10     cmdId
 *   11..   payload
 *   末 2    CRC16（覆盖除自身外全部），小端
 *
 * CRC 参数（反射实现）：
 *   CRC8  poly=0x31 init=0xEE xorout=0x00 refin/refout=true
 *   CRC16 poly=0x1021 init=0x496C xorout=0x0000 refin/refout=true
 */
public final class Duml {

    // ---- 设备地址 -------------------------------------------------------
    public static final int ADDR_INVALID = 0x00;
    public static final int ADDR_CAMERA = 0x01;
    public static final int ADDR_APP = 0x02;
    public static final int ADDR_FC = 0x03;
    public static final int ADDR_GIMBAL = 0x04;
    public static final int ADDR_CENTER = 0x05;
    public static final int ADDR_RC = 0x06;
    public static final int ADDR_WIFI = 0x07;
    public static final int ADDR_DM36X = 0x08;

    public static final int TARGET_APP_TO_GIMBAL = ADDR_APP | (ADDR_GIMBAL << 8);
    public static final int TARGET_APP_TO_WIFI = ADDR_APP | (ADDR_WIFI << 8);
    public static final int TARGET_APP_TO_CAMERA = ADDR_APP | (ADDR_CAMERA << 8);

    // ---- flags ----------------------------------------------------------
    public static final int FLAG_REQUEST = 0x40;
    public static final int FLAG_RESPONSE = 0xC0;
    public static final int FLAG_NOTIFY = 0x00;

    // ---- cmdSet ---------------------------------------------------------
    public static final int CMD_SET_GENERAL = 0x00;
    public static final int CMD_SET_CAMERA = 0x01;
    public static final int CMD_SET_FC = 0x03;
    public static final int CMD_SET_GIMBAL = 0x04;
    public static final int CMD_SET_BATTERY = 0x06;
    public static final int CMD_SET_WIFI = 0x07;

    // ---- 云台指令（cmdSet = 0x04）---------------------------------------
    public static final int GIMBAL_CONTROL_PWM = 0x01;
    public static final int GIMBAL_GET_POSITION = 0x02;
    public static final int GIMBAL_PUSH_POSITION = 0x05;
    public static final int GIMBAL_ANGLE_SET = 0x0A;
    public static final int GIMBAL_SPEED_CTRL = 0x0C;
    public static final int GIMBAL_ABS_ANGLE = 0x14;
    public static final int GIMBAL_MOVEMENT = 0x15;
    public static final int GIMBAL_SET_MODE = 0x4C;

    // ---- 配网/配对指令（cmdSet = 0x07）----------------------------------
    public static final int WIFI_SET_PAIRING_PIN = 0x45;
    public static final int WIFI_PAIRING_APPROVED = 0x46;
    public static final int WIFI_CONNECT = 0x47;

    public static final int GIMBAL_MODE_LOCK = 0;
    public static final int GIMBAL_MODE_FOLLOW = 1;
    public static final int GIMBAL_MODE_FPV = 2;

    private static final int[] CRC8_TABLE = new int[256];
    private static final int[] CRC16_TABLE = new int[256];
    private static final AtomicInteger SEQ = new AtomicInteger(0x0100);

    static {
        for (int i = 0; i < 256; i++) {
            int c8 = i;
            int c16 = i;
            for (int bit = 0; bit < 8; bit++) {
                c8 = (c8 & 1) != 0 ? (c8 >>> 1) ^ 0x8C : c8 >>> 1;
                c16 = (c16 & 1) != 0 ? (c16 >>> 1) ^ 0x8408 : c16 >>> 1;
            }
            CRC8_TABLE[i] = c8 & 0xFF;
            CRC16_TABLE[i] = c16 & 0xFFFF;
        }
    }

    private Duml() {
    }

    public static int crc8(byte[] data, int offset, int length) {
        int crc = 0xEE;
        for (int i = 0; i < length; i++) {
            crc = CRC8_TABLE[(crc ^ (data[offset + i] & 0xFF)) & 0xFF];
        }
        return crc & 0xFF;
    }

    public static int crc16(byte[] data, int offset, int length) {
        int crc = 0x496C;
        for (int i = 0; i < length; i++) {
            crc = (CRC16_TABLE[(crc ^ (data[offset + i] & 0xFF)) & 0xFF] ^ (crc >>> 8)) & 0xFFFF;
        }
        return crc;
    }

    public static void resetSequence() {
        SEQ.set(0x0100);
    }

    public static byte[] build(int target, int flags, int cmdSet, int cmdId, byte[] payload) {
        int payloadLength = payload == null ? 0 : payload.length;
        int total = 13 + payloadLength;
        if (total > 1021) {
            throw new IllegalArgumentException("payload too long: " + payloadLength);
        }

        byte[] buf = new byte[total];
        buf[0] = 0x55;
        buf[1] = (byte) (total & 0xFF);
        buf[2] = (byte) (((total >> 8) & 0x03) | (1 << 2));
        buf[3] = (byte) crc8(buf, 0, 3);

        buf[4] = (byte) (target & 0xFF);
        buf[5] = (byte) ((target >> 8) & 0xFF);

        int seq = SEQ.getAndIncrement() & 0xFFFF;
        buf[6] = (byte) ((seq >> 8) & 0xFF);
        buf[7] = (byte) (seq & 0xFF);

        buf[8] = (byte) flags;
        buf[9] = (byte) cmdSet;
        buf[10] = (byte) cmdId;

        if (payloadLength > 0) {
            System.arraycopy(payload, 0, buf, 11, payloadLength);
        }

        int crc = crc16(buf, 0, total - 2);
        buf[total - 2] = (byte) (crc & 0xFF);
        buf[total - 1] = (byte) ((crc >> 8) & 0xFF);
        return buf;
    }

    /** 从缓冲区偏移处解析一帧，长度不够或帧头不对返回 null。 */
    public static Msg parse(byte[] data, int offset, int available) {
        if (data == null || available < 13) {
            return null;
        }
        if ((data[offset] & 0xFF) != 0x55) {
            return null;
        }
        int total = (data[offset + 1] & 0xFF) | ((data[offset + 2] & 0x03) << 8);
        if (total < 13 || total > available || total > 1021) {
            return null;
        }
        int expect = crc16(data, offset, total - 2);
        int actual = (data[offset + total - 2] & 0xFF) | ((data[offset + total - 1] & 0xFF) << 8);

        int sender = data[offset + 4] & 0xFF;
        int receiver = data[offset + 5] & 0xFF;
        int msgId = ((data[offset + 6] & 0xFF) << 8) | (data[offset + 7] & 0xFF);
        int flags = data[offset + 8] & 0xFF;
        int cmdSet = data[offset + 9] & 0xFF;
        int cmdId = data[offset + 10] & 0xFF;

        byte[] payload = new byte[total - 13];
        System.arraycopy(data, offset + 11, payload, 0, payload.length);

        return new Msg(sender, receiver, msgId, flags, cmdSet, cmdId, payload, expect == actual, total);
    }

    // ---- 字符串打包 ------------------------------------------------------
    public static byte[] packString(String value) {
        byte[] raw = value.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[raw.length + 1];
        out[0] = (byte) raw.length;
        System.arraycopy(raw, 0, out, 1, raw.length);
        return out;
    }

    public static String unpackString(byte[] buf, int offset) {
        if (offset >= buf.length) {
            return "";
        }
        int len = buf[offset] & 0xFF;
        if (offset + 1 + len > buf.length) {
            return "";
        }
        return new String(buf, offset + 1, len, StandardCharsets.UTF_8);
    }

    public static int packedStringLength(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length + 1;
    }

    public static String hex(byte[] data) {
        if (data == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder(data.length * 3);
        for (byte b : data) {
            sb.append(String.format(Locale.US, "%02X ", b & 0xFF));
        }
        return sb.toString().trim();
    }

    /** 解析后的一帧。 */
    public static final class Msg {
        public final int sender;
        public final int receiver;
        public final int msgId;
        public final int flags;
        public final int cmdSet;
        public final int cmdId;
        public final byte[] payload;
        public final boolean crcOk;
        public final int totalLength;

        Msg(int sender, int receiver, int msgId, int flags, int cmdSet, int cmdId,
            byte[] payload, boolean crcOk, int totalLength) {
            this.sender = sender;
            this.receiver = receiver;
            this.msgId = msgId;
            this.flags = flags;
            this.cmdSet = cmdSet;
            this.cmdId = cmdId;
            this.payload = payload;
            this.crcOk = crcOk;
            this.totalLength = totalLength;
        }

        public boolean isTelemetry() {
            return flags == FLAG_NOTIFY;
        }

        public short s16(int index) {
            if (index + 1 >= payload.length) {
                return 0;
            }
            return (short) ((payload[index] & 0xFF) | ((payload[index + 1] & 0xFF) << 8));
        }

        public String describe() {
            return String.format(Locale.US,
                    "s=%02X r=%02X id=%04X f=%02X set=%02X cmd=%02X len=%d crc=%s",
                    sender, receiver, msgId, flags, cmdSet, cmdId, payload.length, crcOk ? "ok" : "BAD");
        }
    }
}
