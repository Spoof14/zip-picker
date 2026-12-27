package io.github.spoof14.zippicker;

/** The link itself no longer works, so no other file can be downloaded from it either. */
class LinkException extends PickerException {
    LinkException(String message) {
        super(message);
    }
}
