package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.io.IOException;

/** A line from the sandbox went over the cap before its newline. Nothing of it is kept. */
public class LineTooLongException extends IOException {

    public LineTooLongException() {
        super("The sandbox sent a line over the size limit.");
    }
}
