# Universal-Card-Reader
An android app that checks the balance of different ic cards

# Octopus Cards
If you want the raw data collected from some Octopus cards, please read the files in the "Octopus Data" folder.

How to convert the raw value of service 0x0117 into readable card balance (16 bytes):
1. Take byte 2 and byte 3.
2. Join them into one number.
3. Subtract 350 from that number.
4. Divide the result by 10.
5. That gives the balance in Hong Kong Dollars (HKD).
Example:
If byte 2 = 0x06 and byte 3 = 0x5E, the number is 0x065E = 1630
Then:
 (1630 - 350) / 10 = 128.0 → that means the balance is HK$128.0

Difference between cards distributed before / after 1/10/2017:
Before: The balance is exactly same with the raw value
After: The balance is $15.0 less than the raw value

**How to calculate Octopus - China T-union card exchange rate:**
Exchange rate ≥ by 0.001 = T-union balance / Octopus balance (truncate to 3 decimal places)

# Android Octopus (AO) Cards
`AORead` communicates with Mobile Octopus (HCE) cards:
1. Selects the Octopus HCE application (`AID A0000005500011`) to extract key metadata and the 8-byte `iDm`, then queries card mode via APDU `F3 A6 00 00 05`.
2. Probes ordered parameter profiles (`cmdVer`, `segment`, `algo`) using `GET_CARD` (`F3 A0`) with a 16-byte random nonce and CRC-16/MCRF4XX checksum, re-selecting the AID before retries.
3. Streams multi-chunk responses, verifies each chunk's CRC-16, and parses TLV (`cmdVer=1`) or binary (`cmdVer=0`) payloads to decode the formatted card number and `iDm` from Tag `0xC3` (`refImgBuf`). The remaining sub-image body and balance data are AES-encrypted.

# China T-Union Cards
Read the PPSE (Proximity Payment System Environment) of the card
All T-Union cards should contain an application called MOT_T_EP with the AID A000000632010105
The card number should be found in the response of selecting the application in the form of 03 10 4X XX XX XX XX XX XX XX

The balance can be read using the APDU command 80 5C 00 02 04  
It should reply 4 bytes of data in hexadecimal
The actual value needs to be divided by 100 because the returned value is in cents

# EasyCard
`EasyCardRead` supports both newer CPU and legacy `MifareClassic` EasyCards:
1. **CPU Cards (`IsoDep`):** Selects `AID A000000322100701`, then sends APDU `80 30 00 00 08 01 02 01 03 02 02 02 01` to read card data. Bytes `1..8` yield the card number, and bytes `39..40` (16-bit little-endian) give the balance.
2. **Legacy Cards (`MifareClassic`):** Authenticates Sector 2 with a user-configured Key A from `SharedPreferences` (`Sector2Keys`, keyed by UID, defaulting to `FFFFFFFFFFFF`), reads Sector 2 Block 1, and decodes bytes `0..1` as a 16-bit little-endian balance.

# Macau Pass
`MPassRead` currently only reads 4th generation Macau Pass cards:
1. Selects the hybrid T-Union AID (`414D544A41564143415244` / `AMTJAVACARD`), followed by the Macau Pass application AID (`B0C4C3C5CDA8C7AEB0FC`), extracting the card number from the response payload.
2. Queries the balance via APDU `80 5C 00 02 04`, interpreting the 4-byte big-endian integer using `(rawValue / 10.0) - 10.0` to yield the readable balance.
3. Sends additional `READ BINARY` (`00 B0`) and `READ RECORD` (`00 B2`) APDUs to dump raw file data.
