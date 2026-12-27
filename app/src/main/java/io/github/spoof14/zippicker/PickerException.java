package io.github.spoof14.zippicker;

import java.io.IOException;

/** An error whose message is meant for the user, and which retrying won't fix. */
class PickerException extends IOException {
    PickerException(String message) {
        super(message);
    }
}
