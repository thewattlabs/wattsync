# SIV test vectors

`siv_testcases.txt` contains a subset of the AES-SIV (RFC 5297) test vectors
from the Cryptomator `siv-mode` project
(https://github.com/cryptomator/siv-mode, `src/test/resources/testcases.txt`),
which are derived from the official RFC 5297 test vectors.

Source license: MIT License, Copyright (c) 2015-2017 Cryptomator.

Format per line: `ctrKey;macKey;plaintext;adCount;ad1;...;adN;ciphertext`,
all hex-encoded (empty string = empty byte array).
