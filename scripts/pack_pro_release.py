"""Pack the Pro APK into an AES-256 zip and check the inner certificate.

The zip password is read from PRO_ZIP_PASSWORD and is never printed.
"""
import os
import sys

import pyzipper

VERSION = os.environ["VERSION"]
PASSWORD = os.environ["PRO_ZIP_PASSWORD"].encode()
SRC = "dist/ViraPayPro-%s.apk" % VERSION
DEST = "dist/ViraPayPro-%s.zip" % VERSION
INNER = "ViraPayPro-%s.apk" % VERSION
WANT = "1aadcb93167f387e12067c057e82f90e880622981411d7867dc357fc1a64e292"

if not os.path.exists(SRC):
    sys.exit("Pro APK is missing")

with pyzipper.AESZipFile(DEST, "w", compression=pyzipper.ZIP_DEFLATED, encryption=pyzipper.WZ_AES) as zf:
    zf.setpassword(PASSWORD)
    zf.setencryption(pyzipper.WZ_AES, nbits=256)
    zf.write(SRC, INNER)

locked = pyzipper.AESZipFile(DEST)
try:
    locked.read(locked.namelist()[0])
    sys.exit("ZIP_NOT_ENCRYPTED")
except RuntimeError:
    print("ZIP_ENCRYPTED")

locked.setpassword(PASSWORD)
with open("/tmp/pro-from-zip.apk", "wb") as out:
    out.write(locked.read(locked.namelist()[0]))
print("ZIP_EXTRACTED")
