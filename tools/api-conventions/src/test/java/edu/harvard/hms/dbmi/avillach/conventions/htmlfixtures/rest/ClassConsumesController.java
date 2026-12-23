package edu.harvard.hms.dbmi.avillach.conventions.htmlfixtures.rest;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** A controller whose class-level mapping sets the HTML content type its handler inherits. */
@RestController
@RequestMapping(path = "/inherited", consumes = "text/html")
public class ClassConsumesController {

    @PostMapping
    public void inheritsHtml(@RequestBody String body) {}
}
