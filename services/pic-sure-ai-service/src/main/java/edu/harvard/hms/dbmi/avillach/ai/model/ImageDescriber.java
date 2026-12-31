package edu.harvard.hms.dbmi.avillach.ai.model;

import java.util.List;

/**
 * Asks the main model about images in a request of its own and returns text, so an image never joins the conversation and is sent once.
 * What comes back is as untrusted as the image: a picture can hold text that reads like instructions. Offered only where
 * {@code picsure.ai.workbench.gate.include-images} is on, since a text-only model refuses the request.
 */
public interface ImageDescriber {

    /**
     * @param pngs the images, in order
     * @param question what to find out, or null or blank for a general description
     * @return what the model says of them, cut and marked as cut when it is very long
     * @throws ModelUnavailableException when the model refuses the request, cannot be reached or says nothing
     */
    String describe(List<byte[]> pngs, String question);
}
