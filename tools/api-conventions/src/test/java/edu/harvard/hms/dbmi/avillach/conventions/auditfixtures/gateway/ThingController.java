package edu.harvard.hms.dbmi.avillach.conventions.auditfixtures.gateway;

import edu.harvard.dbmi.avillach.logging.AuditEvent;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/** Handlers of a gateway-labelled module, each meeting the gateway's label table in a different way. */
@RestController
@RequestMapping("/things")
public class ThingController {

    @AuditEvent(type = "OTHER", action = "thing.list")
    @GetMapping
    public String list() {
        return "";
    }

    @AuditEvent(type = "ADMIN", action = "thing.modify")
    @PostMapping("/{id:[0-9]{1,3}}")
    public String modify(@PathVariable("id") String id) {
        return "";
    }

    @AuditEvent(type = "ADMIN", action = "thing.delete")
    @DeleteMapping("/{id}")
    public String delete(@PathVariable("id") String id) {
        return "";
    }

    @AuditEvent(type = "ADMIN", action = "thing.legacy")
    @RequestMapping(value = "/legacy", method = RequestMethod.PUT)
    public String legacy() {
        return "";
    }

    @AuditEvent(type = "OTHER", action = "thing.info")
    @GetMapping("/info/details")
    public String info() {
        return "";
    }

    @AuditEvent(type = "OTHER", action = "internal_thing.read")
    @GetMapping("/internal/raw")
    public String internalRead() {
        return "";
    }

    @GetMapping("/unlabelled")
    public String unlabelled() {
        return "";
    }
}
