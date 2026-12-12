package com.cc01cc.p.xihe.cp.plugin.records;

import com.cc01cc.p.xihe.cp.plugin.kv.PluginKvClaims;
import com.cc01cc.p.xihe.cp.plugin.kv.PluginKvTokenFilter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import java.util.UUID;

@RestController
@RequestMapping("/internal/v1/plugin-bindings/{bindingId}/records")
@ConditionalOnProperty(name = "cp.plugin.enabled", havingValue = "true")
public class PluginRecordsController {
    private static final String CLAIMS = PluginKvTokenFilter.CLAIMS_ATTRIBUTE;
    private final PluginRecordsService service;
    public PluginRecordsController(PluginRecordsService service) {
        this.service = service;
    }
    @GetMapping("/{collection}/{id}")
    public PluginRecordsService.Item read(
            @RequestAttribute(name = CLAIMS, required = false) PluginKvClaims claims,
            @PathVariable UUID bindingId,
            @PathVariable String collection,
            @PathVariable String id) {
        return service.read(claims, bindingId, collection, id);
    }
    @GetMapping("/{collection}")
    public PluginRecordsService.Page list(
            @RequestAttribute(name = CLAIMS, required = false) PluginKvClaims claims,
            @PathVariable UUID bindingId,
            @PathVariable String collection,
            @RequestParam(required = false) String filter,
            @RequestParam(required = false) String sort,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        return service.list(claims, bindingId, collection, filter, sort, limit, cursor);
    }
    @PostMapping("/{collection}")
    public ResponseEntity<PluginRecordsService.Item> create(
            @RequestAttribute(name = CLAIMS, required = false) PluginKvClaims claims,
            @PathVariable UUID bindingId,
            @PathVariable String collection,
            @RequestBody PluginRecordsWriteRequest body) {
        PluginRecordsService.Item item =
                service.write(claims, bindingId, collection, null, body.doc());
        return ResponseEntity.status(HttpStatus.CREATED).body(item);
    }
    @PutMapping("/{collection}/{id}")
    public PluginRecordsService.Item write(
            @RequestAttribute(name = CLAIMS, required = false) PluginKvClaims claims,
            @PathVariable UUID bindingId,
            @PathVariable String collection,
            @PathVariable String id,
            @RequestBody PluginRecordsWriteRequest body) {
        return service.write(claims, bindingId, collection, id, body.doc());
    }
    @DeleteMapping("/{collection}/{id}")
    public ResponseEntity<Void> delete(
            @RequestAttribute(name = CLAIMS, required = false) PluginKvClaims claims,
            @PathVariable UUID bindingId,
            @PathVariable String collection,
            @PathVariable String id) {
        service.delete(claims, bindingId, collection, id);
        return ResponseEntity.noContent().build();
    }
}
