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
import androidx.activity.EdgeToEdge;
import androidx.appcompat.app.AppCompatActivity;
import java.io.IOException;
import java.util.Arrays;

public class TangoRead extends AppCompatActivity {

    private NfcAdapter nfcAdapter;
    TextView balance_text;
    ImageView back;
    StringBuilder DetailedInfoString;
    TextView DetailedInfo;
    TextView title;
    String CardNo;
    String balanceString;

    @SuppressLint("MissingInflatedId")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);
        setContentView(R.layout.activity_generic_read);
        title = findViewById(R.id.title);
        title.setText("Tango");
        nfcAdapter = NfcAdapter.getDefaultAdapter(this);
        DetailedInfo = findViewById(R.id.DetailedInfo);
        back = findViewById(R.id.back);
        back.setOnClickListener(View -> {
            Intent intent = new Intent(TangoRead.this, MainActivity.class);
            startActivity(intent);
        });

        balance_text = findViewById(R.id.balance);
        if (nfcAdapter == null || !nfcAdapter.isEnabled()) {
            DetailedInfo.setText("NFC is not available or enabled on this device.");
        }
    }
    private void onCardTap(Tag tag) {
        Log.d("Debug", "Card Tapped!");
        balance_text.setText("-");
        Toast.makeText(this, "Reading Card...", Toast.LENGTH_LONG).show();
        DetailedInfoString = new StringBuilder("");
        IsoDep isoDep = IsoDep.get(tag);

        if (isoDep == null) {
            DetailedInfo.setText("This is not an IsoDep card");
            return;
        }

        try {
            isoDep.connect();

            byte[] AppletSelect = new byte[]{(byte) 0x00, (byte) 0xA4, 0x04, 0x00, (byte) 0x05, (byte) 0xF0, 0x00, (byte) 0x86, 0x42, 0x00};

            byte[] responseApplication1 = isoDep.transceive(AppletSelect);
            String Application1RawData = bytesToHex(responseApplication1);
            DetailedInfoString.append("Application 1 Raw Data:\n").append(Application1RawData);
            DetailedInfo.setText(DetailedInfoString.toString());

            if (Application1RawData.endsWith("90 00") && responseApplication1.length >= 38) {
                DetailedInfoString.append("\n\nApplet card detected!");
                DetailedInfo.setText(DetailedInfoString);
                CardNo = bytesToHex(Arrays.copyOfRange(responseApplication1, 4, 10)).replace(" ", "");
                Log.d("CardNo", CardNo);
                balanceString = bytesToHex(Arrays.copyOfRange(responseApplication1, 1, 4)).replace(" ", "");
                if (balanceString.equals("86A000")) {
                    Log.d("Account type: ", "Online (Tango Account)");
                    DetailedInfoString.append("\n\nThis card is linked with a Tango Wallet account." + "\n\nCard No.: " + CardNo);
                } else if (balanceString.equals("86AB00")) {
                    Log.d("Account type: ", "Online (Other Payment Method)");
                    DetailedInfoString.append("\n\nThis card is linked to an external payment service provider." + "\n\nCard No.: " + CardNo);
                } else {
                    DetailedInfoString.append("\n\nCard No.: " + CardNo).append("\n\nBalance: $" + CalculateBalance(balanceString));
                    balance_text.setText("$" + CalculateBalance(balanceString));
                }
                ReadFinish(isoDep);

                DetailedInfo.setText(DetailedInfoString);

                isoDep.close();
            } else {
                DetailedInfoString.append("\n\nThis is not a Tango card");
                DetailedInfo.setText(DetailedInfoString);
            }
        } catch (IOException e) {
            Log.e("Error", "Error reading card", e);
            DetailedInfoString.append("\n\nError communicating with card: ").append(e.getMessage());
        }
    }
    @Override
    protected void onResume() {
        super.onResume();
        // Enable Reader Mode when activity is resumed
        if (nfcAdapter != null) {
            Bundle options = new Bundle();
            options.putInt(NfcAdapter.EXTRA_READER_PRESENCE_CHECK_DELAY, 250);

            nfcAdapter.enableReaderMode(
                    this,
                    new NfcAdapter.ReaderCallback() {
                        @Override
                        public void onTagDiscovered(Tag tag) {
                            // This callback will be triggered when a tag is detected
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

    /*------------Data Processing Methods------------ */
    private void ReadFinish(IsoDep isoDep) {
        try {
            byte[] header = new byte[]{(byte) 0x86, (byte) 0x80};
            isoDep.transceive(header);
        } catch (IOException e) {
            Log.e("Error", "Error reading card", e);
        }
    }
    public double CalculateBalance (String balanceString){
        if (balanceString.startsWith("86A")){
            Log.d("Error", "The balance string looks like it's coming from a card with an online account.");
            return 0.0;
        } else if (balanceString.startsWith("F")) { //Negative balance
            balanceString = balanceString.substring(2, balanceString.length());
            String dollars = balanceString.substring(0, balanceString.length() - 2);
            String cents = balanceString.substring(balanceString.length() - 2);
            return Math.round(Float.parseFloat(dollars + "." + cents) * 10.0) / 10.0 * -1;
        } else { // Normal balance
            if (balanceString.length() < 3) {
                balanceString = String.format("%03d", Integer.parseInt(balanceString));
            }
            String dollars = balanceString.substring(0, balanceString.length() - 2);
            String cents = balanceString.substring(balanceString.length() - 2);
            return Math.round(Float.parseFloat(dollars + "." + cents) * 10.0) / 10.0;
        }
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