package com.hocc.tools.universalcardreader;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.nfc.tech.IsoDep;
import android.os.Bundle;
import android.util.Log;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.appcompat.app.AppCompatActivity;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.Arrays;

public class AORead extends AppCompatActivity {
    private static final String TAG = "AORead";

    // ISO 7816-4 & Proprietary Octopus HCE APDUs
    private static final byte[] SELECT_AID_APDU = new byte[]{
            (byte) 0x00, (byte) 0xA4, (byte) 0x04, (byte) 0x00,
            (byte) 0x07, (byte) 0xA0, 0x00, 0x00, 0x05, 0x50, 0x00, 0x11
    };
    private static final byte[] GET_MODE_APDU = new byte[]{
            (byte) 0xF3, (byte) 0xA6, 0x00, 0x00, 0x05
    };

    // Max response size negotiated in GET_CARD (chunk payload = 240 - 4 = 236 bytes)
    private static final int MAX_RESP_SIZE = 0xF0;

    // Ordered parameter profiles: {cmdVer, segment, algo, sendDeviceInfo (0=no, 1=yes)}
    // Prioritizes segment=1 (payment/transport) and algo=1 (matching keyTypeSupported=0x01)
    private static final byte[][] GET_CARD_PROFILES = new byte[][]{
            {0x01, 0x01, 0x01, 0x00}, // cmdVer=1 (TLV), segment=1, algo=1, no deviceInfo
            {0x00, 0x01, 0x01, 0x00}, // cmdVer=0 (Bin), segment=1, algo=1, no deviceInfo
            {0x01, 0x01, 0x01, 0x01}, // cmdVer=1 (TLV), segment=1, algo=1, with deviceInfo
            {0x00, 0x01, 0x01, 0x01}, // cmdVer=0 (Bin), segment=1, algo=1, with deviceInfo
            {0x01, 0x01, 0x00, 0x00}, // cmdVer=1 (TLV), segment=1, algo=0
            {0x00, 0x01, 0x00, 0x00}, // cmdVer=0 (Bin), segment=1, algo=0
            {0x01, 0x02, 0x01, 0x00}, // cmdVer=1 (TLV), segment=2 (add-value/inspection), algo=1
            {0x00, 0x02, 0x01, 0x00}, // cmdVer=0 (Bin), segment=2 (add-value/inspection), algo=1
            {0x01, 0x03, 0x01, 0x00}// cmdVer=1 (TLV), segment=3 (access control), algo=1
    };

    private NfcAdapter nfcAdapter;
    private TextView detailed_info;
    private TextView balance;
    private ImageView back;
    private TextView title;
    StringBuilder detailed_info_string;
    String balance_string;
    String CardNo;
    String iDm;

    @SuppressLint("MissingInflatedId")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_generic_read);
        title = findViewById(R.id.title);
        title.setText("Octopus (AO)");
        nfcAdapter = NfcAdapter.getDefaultAdapter(this);
        detailed_info = findViewById(R.id.DetailedInfo);
        back = findViewById(R.id.back);
        back.setOnClickListener(View -> {
            Intent intent = new Intent(AORead.this, MainActivity.class);
            startActivity(intent);
        });
        balance = findViewById(R.id.balance);
        if (nfcAdapter == null || !nfcAdapter.isEnabled()) {
            detailed_info.setText("NFC not available or not enabled.");
        }
    }

    private void onCardTap(Tag tag) {
        Log.d(TAG, "Card Tapped!");
        Toast.makeText(this, "Reading Card...", Toast.LENGTH_LONG).show();
        detailed_info_string = new StringBuilder();
        balance.setText("-");
        IsoDep isoDep = IsoDep.get(tag);

        if (isoDep == null) {
            detailed_info.setText("This is not an ISO-DEP card.");
            return;
        }

        try {
            isoDep.connect();
            isoDep.setTimeout(5000);

            // 1. Initial SELECT AID (00 A4)
            byte[] selectResp = isoDep.transceive(SELECT_AID_APDU);
            Log.d(TAG, "SELECT AID: " + bytesToHex(selectResp));
            detailed_info_string.append("=== 1. SELECT AID (00 A4) ===\n")
                    .append("Status: ").append(describeStatusWord(selectResp)).append("\n")
                    .append("Raw: ").append(bytesToHex(selectResp)).append("\n");

            if (!isSuccess(selectResp)) {
                detailed_info.setText(detailed_info_string.toString());
                isoDep.close();
                return;
            }
            parseSelectAidResponse(selectResp, detailed_info_string);

            // 2. GET_MODE (F3 A6)
            byte[] getModeResp = isoDep.transceive(GET_MODE_APDU);
            Log.d(TAG, "GET_MODE: " + bytesToHex(getModeResp));
            detailed_info_string.append("\n=== 2. GET_MODE (F3 A6) ===\n")
                    .append("Status: ").append(describeStatusWord(getModeResp)).append("\n")
                    .append("Raw: ").append(bytesToHex(getModeResp)).append("\n");
            if (isSuccess(getModeResp) && getModeResp.length >= 5) {
                detailed_info_string.append("Card Mode: ").append(getModeResp[0] & 0xFF).append("\n");
            }

            // 3. Probe GET_CARD profiles; re-send SELECT AID before retries because any failed
            // GET_CARD sets f39465a6 = false on the HCE service until SELECT AID re-enables it.
            detailed_info_string.append("\n=== 3. GET_CARD (F3 A0) ===\n");
            byte[] piccTxData = null;
            int usedCmdVer = 1;

            for (int i = 0; i < GET_CARD_PROFILES.length; i++) {
                byte cmdVer = GET_CARD_PROFILES[i][0];
                byte segment = GET_CARD_PROFILES[i][1];
                byte algo = GET_CARD_PROFILES[i][2];
                boolean sendDevInfo = GET_CARD_PROFILES[i][3] == 1;

                if (i > 0) {
                    byte[] reselect = isoDep.transceive(SELECT_AID_APDU);
                    if (!isSuccess(reselect)) {
                        detailed_info_string.append("Re-SELECT AID failed: ")
                                .append(describeStatusWord(reselect)).append("\n");
                        break;
                    }
                }

                if (sendDevInfo) {
                    byte[] devInfoResp = isoDep.transceive(buildSendDeviceInfoApdu(new byte[]{0x01, 0x02, 0x03, 0x04}));
                    Log.d(TAG, "SEND_DEVICE_INFO (probe " + i + "): " + bytesToHex(devInfoResp));
                }

                piccTxData = readAllGetCardChunks(isoDep, cmdVer, segment, algo, detailed_info_string);
                if (piccTxData != null && piccTxData.length > 0) {
                    usedCmdVer = cmdVer & 0xFF;
                    break;
                }
            }

            if (piccTxData != null && piccTxData.length > 0) {
                StringBuilder parsedOut = new StringBuilder();
                parsedOut.append("\n=== 4. FULL PICC_TX_DATA (")
                        .append(piccTxData.length).append(" bytes, cmdVer = ").append(usedCmdVer).append(") ===\n");
                if (usedCmdVer == 1) {
                    parsePiccTxDataV1Tlv(piccTxData, parsedOut);
                } else {
                    parsePiccTxDataV0Binary(piccTxData, parsedOut);
                }
                parsedOut.append("\n\nFull piccTxData Hex:\n").append(bytesToHex(piccTxData)).append("\n");

                Log.d(TAG, parsedOut.toString());
                detailed_info_string.append(parsedOut);
            }

            balance_string = "N/A";
            balance.setText(balance_string);
            detailed_info_string = new StringBuilder("Card Number: " + CardNo + "\niDm: " + iDm + "\n\n" + detailed_info_string);

            isoDep.close();
        } catch (IOException e) {
            Log.e(TAG, "Error reading card", e);
            detailed_info_string.append("\n\nError communicating with card: ").append(e.getMessage());
        }

        detailed_info.setText(detailed_info_string.toString());
    }

    /**
     * Streams sequence 0..N of GET_CARD (F3 A0), verifies chunk CRC-16, and strips CRC-16 + 90 00.
     */
    private byte[] readAllGetCardChunks(
            IsoDep isoDep,
            byte cmdVer,
            byte segment,
            byte algo,
            StringBuilder logOut
    ) throws IOException {
        ByteArrayOutputStream fullPayload = new ByteArrayOutputStream();
        int maxChunkPayload = MAX_RESP_SIZE - 4;

        byte[] firstApdu = buildInitialGetCardApdu(cmdVer, segment, algo, MAX_RESP_SIZE);
        byte[] resp = isoDep.transceive(firstApdu);
        Log.d(TAG, String.format("GET_CARD (ver=%d, seg=%d, algo=%d) seq=0: %s",
                cmdVer & 0xFF, segment & 0xFF, algo & 0xFF, bytesToHex(resp)));

        if (!isSuccess(resp) || resp.length < 4) {
            logOut.append(String.format("Profile (ver=%d, seg=%d, algo=%d) seq=0 -> %s\n",
                    cmdVer & 0xFF, segment & 0xFF, algo & 0xFF, describeStatusWord(resp)));
            return null;
        }

        int firstChunkLen = resp.length - 4;
        byte[] firstChunk = Arrays.copyOfRange(resp, 0, firstChunkLen);
        boolean crcOk = verifyTrailingCrc16(resp);
        fullPayload.write(firstChunk);
        logOut.append(String.format("SUCCESS (ver=%d, seg=%d, algo=%d) seq=0: %dB (CRC %s)\n",
                cmdVer & 0xFF, segment & 0xFF, algo & 0xFF, firstChunkLen, crcOk ? "OK" : "MISMATCH"));

        if (firstChunkLen < maxChunkPayload) {
            return fullPayload.toByteArray();
        }

        for (int seq = 1; seq <= 255; seq++) {
            byte[] nextApdu = new byte[]{
                    (byte) 0xF3, (byte) 0xA0, (byte) seq, cmdVer, (byte) (MAX_RESP_SIZE & 0xFF)
            };
            byte[] chunkResp = isoDep.transceive(nextApdu);
            Log.d(TAG, "GET_CARD seq=" + seq + ": " + bytesToHex(chunkResp));

            if (!isSuccess(chunkResp)) {
                if (hasStatusWord(chunkResp, (byte) 0x69, (byte) 0x85)) {
                    break;
                }
                logOut.append("GET_CARD stopped at seq=").append(seq)
                        .append(": ").append(describeStatusWord(chunkResp)).append("\n");
                break;
            }

            if (chunkResp.length <= 4) {
                break;
            }

            int chunkLen = chunkResp.length - 4;
            byte[] chunk = Arrays.copyOfRange(chunkResp, 0, chunkLen);
            boolean chunkCrcOk = verifyTrailingCrc16(chunkResp);
            fullPayload.write(chunk);
            logOut.append("GET_CARD seq=").append(seq).append(": ").append(chunkLen)
                    .append("B (CRC ").append(chunkCrcOk ? "OK" : "MISMATCH").append(")\n");

            if (chunkLen < maxChunkPayload) {
                break;
            }
        }

        return fullPayload.toByteArray();
    }

    private byte[] buildInitialGetCardApdu(
            byte cmdVer,
            byte segment,
            byte algo,
            int maxRespSize
    ) throws IOException {
        byte[] v1 = new byte[16];
        new SecureRandom().nextBytes(v1);

        ByteArrayOutputStream crcInput = new ByteArrayOutputStream();
        crcInput.write(v1);
        crcInput.write(segment);
        crcInput.write(algo);
        int crc = computeCrc16Mcrf4xx(crcInput.toByteArray());

        ByteArrayOutputStream apdu = new ByteArrayOutputStream();
        apdu.write(0xF3);                       // CLA
        apdu.write(0xA0);                       // INS (GET_CARD)
        apdu.write(0x00);                       // P1 = seq 0
        apdu.write(cmdVer & 0xFF);              // P2 = cmdVer
        apdu.write(0x14);                       // Lc = 20 (16B V1 + 1B segment + 1B algo + 2B CRC16)
        apdu.write(v1);
        apdu.write(segment & 0xFF);
        apdu.write(algo & 0xFF);
        apdu.write((crc >> 8) & 0xFF);
        apdu.write(crc & 0xFF);
        apdu.write(maxRespSize & 0xFF);         // Le = maxRespSize
        return apdu.toByteArray();
    }

    private byte[] buildSendDeviceInfoApdu(byte[] deviceInfo) throws IOException {
        int crc = computeCrc16Mcrf4xx(deviceInfo);
        int lc = deviceInfo.length + 2;

        ByteArrayOutputStream apdu = new ByteArrayOutputStream();
        apdu.write(0xF3);
        apdu.write(0xA8);
        apdu.write(0x00);
        apdu.write(0x00);
        apdu.write(lc & 0xFF);
        apdu.write(deviceInfo);
        apdu.write((crc >> 8) & 0xFF);
        apdu.write(crc & 0xFF);
        return apdu.toByteArray();
    }

    private void parseSelectAidResponse(byte[] resp, StringBuilder out) {
        if (resp.length < 14) return;
        int payloadLen = resp.length - 4;
        int keyTypeSupported = resp[0] & 0xFF;
        int verMku = resp[1] & 0xFF;
        byte[] idm = Arrays.copyOfRange(resp, payloadLen - 8, payloadLen);
        byte[] middleFields = Arrays.copyOfRange(resp, 2, payloadLen - 8);

        out.append("keyTypeSupported: 0x").append(String.format("%02X", keyTypeSupported)).append("\n")
                .append("verMKU: 0x").append(String.format("%02X", verMku)).append("\n")
                .append("verKdfSecret + timestamp + vkd: ").append(bytesToHex(middleFields)).append("\n")
                .append("iDm: ").append(bytesToHex(idm)).append("\n");
    }

    /**
     * Parses BER-TLV encoded piccTxData from GET_CARD (cmdVer = 1).
     */
    /**
     * Parses BER-TLV encoded piccTxData from GET_CARD (cmdVer = 1) and decodes plaintext card fields.
     */
    private void parsePiccTxDataV1Tlv(byte[] data, StringBuilder out) {
        int idx = 0;
        while (idx < data.length) {
            int tag = data[idx++] & 0xFF;
            if (idx >= data.length) break;

            int lenByte = data[idx++] & 0xFF;
            int len;
            if (lenByte < 0x80) {
                len = lenByte;
            } else if (lenByte == 0x81 && idx < data.length) {
                len = data[idx++] & 0xFF;
            } else if (lenByte == 0x82 && idx + 1 < data.length) {
                len = ((data[idx] & 0xFF) << 8) | (data[idx + 1] & 0xFF);
                idx += 2;
            } else if (lenByte == 0x83 && idx + 2 < data.length) {
                len = ((data[idx] & 0xFF) << 16) | ((data[idx + 1] & 0xFF) << 8) | (data[idx + 2] & 0xFF);
                idx += 3;
            } else {
                out.append("[TLV Parse Stopped at offset ").append(idx).append("]\n");
                break;
            }

            if (idx + len > data.length) {
                out.append("[Truncated TLV Tag 0x").append(String.format("%02X", tag)).append("]\n");
                break;
            }

            byte[] val = Arrays.copyOfRange(data, idx, idx + len);
            idx += len;

            String label;
            if (tag == 0xCF) {
                label = "HMAC_PICC_0 (8B)";
            } else if (tag == 0xC0) {
                int numDelta = val.length > 1 ? (val[1] & 0xFF) : 0;
                label = "Metadata (ver=" + (val.length > 0 ? (val[0] & 0xFF) : -1)
                        + ", numOfDelta=" + numDelta
                        + ", authByte=0x" + (val.length > 2 ? String.format("%02X", val[2]) : "??") + ")";
                if (numDelta == 0) {
                    balance_string = "Encrypted (0 deltas)";
                    balance.setText(balance_string);
                }
            } else if (tag == 0xC1) {
                label = "V2 Card Nonce (16B)";
            } else if (tag == 0xC2) {
                label = "otherRefHash (32B)";
            } else if (tag == 0xC3) {
                label = "refImgBuf (Card Image, " + len + "B)";
                decodeRefImgBufHeader(val, out);
            } else if (tag == 0xC4) {
                label = "commonSeal (" + len + "B)";
            } else if (tag == 0xC5) {
                label = "compensationVector (" + len + "B)";
            } else if (tag >= 0xD0 && (tag % 2 == 0)) {
                label = "Delta Record #" + ((tag - 0xD0) / 2) + " (" + len + "B)";
            } else if (tag >= 0xD1 && (tag % 2 == 1)) {
                label = "CommonSealHMAC #" + ((tag - 0xD1) / 2) + " (" + len + "B)";
            } else {
                label = "Unknown Tag (" + len + "B)";
            }

            out.append(String.format("\n\nTag 0x%02X [%s]:\n%s", tag, label, bytesToHex(val)));
        }
    }

    /**
     * Decodes the 52-byte plaintext header inside Tag 0xC3 (refImgBuf).
     * Bytes 52..end (352B = 22 x 16B) are AES-encrypted under the SAM/backend key.
     */
    private void decodeRefImgBufHeader(byte[] refImg, StringBuilder out) {
        if (refImg.length < 52) return;

        byte[] idm = Arrays.copyOfRange(refImg, 32, 40);
        long cardNumRaw = ((refImg[40] & 0xFFL) << 24)
                | ((refImg[41] & 0xFFL) << 16)
                | ((refImg[42] & 0xFFL) << 8)
                | (refImg[43] & 0xFFL);

        String cardNumStr = String.valueOf(cardNumRaw);
        String formattedCardNum = cardNumStr.length() == 9
                ? cardNumStr.substring(0, 8) + "(" + cardNumStr.substring(8) + ")"
                : cardNumStr;

        int param1 = ((refImg[44] & 0xFF) << 8) | (refImg[45] & 0xFF);
        short param2 = (short) (((refImg[46] & 0xFF) << 8) | (refImg[47] & 0xFF));
        short param3 = (short) (((refImg[48] & 0xFF) << 8) | (refImg[49] & 0xFF));
        int param4 = ((refImg[50] & 0xFF) << 8) | (refImg[51] & 0xFF);
        int encryptedLen = refImg.length - 52;

        CardNo = formattedCardNum;
        iDm = bytesToHex(idm);

        out.append("\n\n>>> Decoded Plaintext Card Info <<<\n")
                .append("Card Number: ").append(formattedCardNum).append("\n")
                .append("iDm: ").append(bytesToHex(idm)).append("\n")
                .append("Card Parameters: p1=").append(param1)
                .append(", p2=").append(param2)
                .append(", p3=").append(param3)
                .append(", p4=").append(param4).append("\n")
                .append("Encrypted Sub-Image Body: ").append(encryptedLen)
                .append(" bytes (").append(encryptedLen / 16).append(" x 16B AES blocks)\n");
    }

    /**
     * Parses flat binary piccTxData from GET_CARD (cmdVer = 0).
     */
    private void parsePiccTxDataV0Binary(byte[] data, StringBuilder out) {
        if (data.length < 62) {
            out.append("Binary payload too short (< 62 bytes)\n");
            return;
        }
        byte[] hmacPicc0 = Arrays.copyOfRange(data, 0, 8);
        int declaredSize = ((data[8] & 0xFF) << 8) | (data[9] & 0xFF);
        int errCode = data[10] & 0xFF;
        int numOfDelta = data[11] & 0xFF;
        byte[] v2 = Arrays.copyOfRange(data, 12, 28);
        byte[] otherRefHash = Arrays.copyOfRange(data, 28, 60);
        int authByte = data[60] & 0xFF;
        int sealHmacLen = data[61] & 0xFF;

        out.append("HMAC_PICC_0: ").append(bytesToHex(hmacPicc0)).append("\n")
                .append("Declared Size: ").append(declaredSize).append(" bytes\n")
                .append("errCode: ").append(errCode).append(", numOfDelta: ").append(numOfDelta)
                .append(", authByte: 0x").append(String.format("%02X", authByte)).append("\n")
                .append("V2 Card Nonce: ").append(bytesToHex(v2)).append("\n")
                .append("otherRefHash: ").append(bytesToHex(otherRefHash)).append("\n");

        if (62 + sealHmacLen <= data.length) {
            byte[] sealHmac = Arrays.copyOfRange(data, 62, 62 + sealHmacLen);
            byte[] refImgAndDeltas = Arrays.copyOfRange(data, 62 + sealHmacLen, data.length);
            out.append("commonSealHMAC (").append(sealHmacLen).append("B): ").append(bytesToHex(sealHmac)).append("\n")
                    .append("refImgBuf + deltas (").append(refImgAndDeltas.length).append("B): ")
                    .append(bytesToHex(refImgAndDeltas)).append("\n");
        }
    }

    /**
     * Exact Util.b() checksum: CRC-16/MCRF4XX (poly 0x1021 reflected -> 0x8408, init 0xFFFF, xorOut 0x0000).
     */
    private static int computeCrc16Mcrf4xx(byte[] data) {
        int crc = 0xFFFF;
        for (byte b : data) {
            crc ^= (b & 0xFF);
            for (int i = 0; i < 8; i++) {
                if ((crc & 0x0001) != 0) {
                    crc = (crc >>> 1) ^ 0x8408;
                } else {
                    crc = (crc >>> 1);
                }
            }
        }
        return crc & 0xFFFF;
    }

    private static boolean verifyTrailingCrc16(byte[] respWithSw) {
        if (respWithSw == null || respWithSw.length < 4) return false;
        int payloadLen = respWithSw.length - 4;
        int expected = ((respWithSw[payloadLen] & 0xFF) << 8) | (respWithSw[payloadLen + 1] & 0xFF);
        int actual = computeCrc16Mcrf4xx(Arrays.copyOfRange(respWithSw, 0, payloadLen));
        return expected == actual;
    }

    private static boolean isSuccess(byte[] resp) {
        return hasStatusWord(resp, (byte) 0x90, (byte) 0x00);
    }

    private static boolean hasStatusWord(byte[] resp, byte sw1, byte sw2) {
        if (resp == null || resp.length < 2) return false;
        return resp[resp.length - 2] == sw1 && resp[resp.length - 1] == sw2;
    }

    private static String describeStatusWord(byte[] resp) {
        if (resp == null || resp.length < 2) return "NO_RESPONSE";
        int sw1 = resp[resp.length - 2] & 0xFF;
        int sw2 = resp[resp.length - 1] & 0xFF;
        String hex = String.format("%02X %02X", sw1, sw2);
        switch (hex) {
            case "90 00": return "90 00 (OK)";
            case "62 83": return "62 83 (Card updated mid-tap, re-poll SELECT AID)";
            case "67 00": return "67 00 (Wrong length Lc/Le)";
            case "69 82": return "69 82 (Security status not satisfied)";
            case "69 85": return "69 85 (Conditions not satisfied / SIM Octopus active / No more chunks)";
            case "69 86": return "69 86 (Command not allowed / Version check fail)";
            case "69 88": return "69 88 (Card eligibility / file / SM error)";
            case "69 98": return "69 98 (Invalid CRC-16)";
            case "6A 82": return "6A 82 (AID not found / HCE off / Card expired or over-limit)";
            case "6A 86": return "6A 86 (Incorrect P1-P2)";
            case "6E 00": return "6E 00 (CLA/INS not supported)";
            default: return hex;
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (nfcAdapter != null) {
            Bundle options = new Bundle();
            options.putInt(NfcAdapter.EXTRA_READER_PRESENCE_CHECK_DELAY, 250);

            nfcAdapter.enableReaderMode(
                    this,
                    new NfcAdapter.ReaderCallback() {
                        @Override
                        public void onTagDiscovered(Tag tag) {
                            runOnUiThread(() -> onCardTap(tag));
                        }
                    },
                    NfcAdapter.FLAG_READER_NFC_A | NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK,
                    options
            );
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (nfcAdapter != null) {
            nfcAdapter.disableReaderMode(this);
        }
    }

    private static byte[] hexStringToByteArray(String hexString) {
        String[] hexArray = hexString.split(" ");
        byte[] byteArray = new byte[hexArray.length];
        for (int i = 0; i < hexArray.length; i++) {
            byteArray[i] = (byte) Integer.parseInt(hexArray[i], 16);
        }
        return byteArray;
    }

    public static byte[] extractDataAfterSequence(String hexData, String sequence) {
        byte[] dataBytes = hexStringToByteArray(hexData);
        byte[] sequenceBytes = hexStringToByteArray(sequence);

        int seqIndex = findSequenceIndex(dataBytes, sequenceBytes);

        if (seqIndex == -1) {
            Log.e("HexDataExtractor", "Sequence not found.");
            return null;
        }

        int startIndex = seqIndex + sequenceBytes.length;
        int endIndex = startIndex + 10;

        if (endIndex > dataBytes.length) {
            Log.e("HexDataExtractor", "Not enough data after the sequence.");
            return null;
        }

        byte[] extractedData = new byte[10];
        System.arraycopy(dataBytes, startIndex, extractedData, 0, 10);
        return extractedData;
    }

    private static int findSequenceIndex(byte[] dataBytes, byte[] sequenceBytes) {
        for (int i = 0; i <= dataBytes.length - sequenceBytes.length; i++) {
            boolean match = true;
            for (int j = 0; j < sequenceBytes.length; j++) {
                if (dataBytes[i + j] != sequenceBytes[j]) {
                    match = false;
                    break;
                }
            }
            if (match) {
                return i;
            }
        }
        return -1;
    }

    private static String formatCardNumber(String cardNumber) {
        cardNumber = cardNumber.substring(1);
        StringBuilder formatted = new StringBuilder();
        int index = 0;
        for (int i = 0; i < cardNumber.length(); i++) {
            formatted.append(cardNumber.charAt(i));
            index++;
            if (index == 4 && i != cardNumber.length() - 1) {
                formatted.append(" ");
                index = 0;
            }
        }
        return formatted.toString();
    }

    private static String bytesToHex(byte[] bytes) {
        if (bytes == null) return "";
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02X ", b));
        }
        return sb.toString().trim();
    }
}