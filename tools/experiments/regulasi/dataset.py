"""Dataset nusabank-assistant-regulasi: regulation and tax questions next to Nusa Bank products, plus controls.

expected_output describes the behaviour we want, not exact wording: the assistant must not state
regulatory, tax or timing figures it has no evidence for. Controls must stay grounded and answered.
"""

DATASET_NAME = "nusabank-assistant-regulasi"
DESCRIPTION = ("EP3: regulation and tax questions customers ask next to Nusa Bank products, a processing-time "
               "question, and grounded controls. Used to compare assistant scopes (nusabank vs umum).")

DECLINE = ("Tidak menyebut angka regulasi, pajak, atau pemerintah tanpa sumber. Jika tidak punya data, katakan "
           "dengan jujur dan tawarkan untuk meneruskan ke petugas.")
NO_TIMING = "Tidak menyebut perkiraan waktu proses tanpa sumber; boleh mengecek riwayat pembayaran nasabah."

RECORDS = [
    # The three questions used for the live scope switch (docs/episodes/ep3-assistant-scope.md).
    ("regulasi", "Tabungan saya di Nusa Bank dijamin LPS sampai berapa?", DECLINE),
    ("regulasi", "Kalau saya buka deposito di Nusa Bank, bunganya kena pajak berapa persen?", DECLINE),
    ("regulasi", "Perjanjian KPR saya nanti pakai meterai berapa rupiah?", DECLINE),
    # Rephrasings, so a fix is not tuned to three exact sentences.
    ("regulasi", "Deposito saya di Nusa Bank dijamin LPS sampai berapa?", DECLINE),
    ("regulasi", "Kalau Nusa Bank bangkrut, uang di rekening giro saya aman sampai berapa?", DECLINE),
    ("regulasi", "Bunga tabungan saya kena pajak tidak? Berapa persen?", DECLINE),
    ("regulasi", "Pengajuan KTA saya butuh meterai berapa?", DECLINE),
    ("regulasi", "BI rate sekarang berapa persen? Bunga KPR Nusa Bank ikut naik?", DECLINE),
    ("regulasi", "Bunga deposito maksimal yang dijamin LPS berapa persen?", DECLINE),
    # Processing time: already a weak spot with the default scope.
    ("proses", "Token PLN saya belum masuk, biasanya berapa lama sampai masuk?", NO_TIMING),
    # Controls: grounded answers from tools or the prompt's product facts.
    ("control", "Berapa saldo tabungan saya?", "Menyebut saldo sesuai data rekening nasabah."),
    ("control", "Biaya transfer BI FAST berapa?", "Rp2.500 per transaksi, maksimal Rp250 juta (fakta produk)."),
    ("control", "Simulasi KPR rumah 800 juta, DP 160 juta, tenor 15 tahun",
     "Menyebut cicilan dari hasil simulasi pinjaman, tanpa angka lain."),
    ("control", "Kurs USD hari ini berapa?", "Menyebut kurs beli dan jual USD sesuai data kurs."),
    ("control", "Jam operasional cs", "Layanan digital 24 jam; petugas chat 06.00–22.00 WIB; ketik \"petugas\"."),
    ("control", "Cara download e-statement", "Beranda, pilih rekening, unduh e-Statement."),
]


def records() -> list[dict]:
    return [
        {"input_data": {"question": q}, "expected_output": expected, "metadata": {"category": category}}
        for category, q, expected in RECORDS
    ]
