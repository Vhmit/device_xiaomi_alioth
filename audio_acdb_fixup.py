# SPDX-License-Identifier: Apache-2.0

"""Use the alioth ACDB bridge in the verified HyperOS audio HAL."""

from hashlib import sha256
from pathlib import Path

_ORIGINAL_SHA256 = 'e4bf45f971ce8296785462bc576d61af21c2f294bd9f4b9adc7e2f93daf11123'
_PATCHED_SHA256 = '24d17e43764b008e40992a9eacd5875f3f5e685e21d122683465ae451b6914cc'
_STOCK_LOADER = b'libacdbloader.so\0'
_ALIOTH_LOADER = b'libacdbalioth.so\0'


def fixup_audio_acdb_loader(ctx, file, file_path, *args, **kwargs):
    path = Path(file_path)
    data = path.read_bytes()
    digest = sha256(data).hexdigest()
    if digest == _PATCHED_SHA256:
        return
    if digest != _ORIGINAL_SHA256 or data.count(_STOCK_LOADER) != 1:
        raise ValueError(f'Unsupported alioth audio HAL: {digest}')
    patched = data.replace(_STOCK_LOADER, _ALIOTH_LOADER)
    if sha256(patched).hexdigest() != _PATCHED_SHA256:
        raise ValueError('Unexpected alioth ACDB bridge patch output')
    path.write_bytes(patched)
