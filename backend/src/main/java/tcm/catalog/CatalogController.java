package tcm.catalog;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import tcm.core.UserService.User;

@RestController
@RequestMapping("/api/v1")
class CatalogController {

    record NewManufacturer(String name) {}
    record Confirm(List<Long> ids, boolean substitutable) {}
    record Revoke(String reason) {}

    private final CatalogService catalog;
    private final ImportService imports;
    private final ZhuyinService zhuyin;

    CatalogController(CatalogService catalog, ImportService imports, ZhuyinService zhuyin) {
        this.catalog = catalog;
        this.imports = imports;
        this.zhuyin = zhuyin;
    }

    @GetMapping("/items")
    List<CatalogService.Item> items() {
        return catalog.items();
    }

    @GetMapping("/items/zhuyin")
    ZhuyinService.Result zhuyin(@RequestParam String name) {
        return zhuyin.lookup(CatalogService.normalize(name));
    }

    @PostMapping("/items")
    @ResponseStatus(HttpStatus.CREATED)
    CatalogService.Created createItem(@AuthenticationPrincipal User actor, @RequestBody CatalogService.NewItem body) {
        return catalog.createItem(actor.id(), body);
    }

    @PutMapping("/items/{id}")
    void editItem(@AuthenticationPrincipal User actor, @PathVariable long id,
                  @RequestBody CatalogService.ItemEdit body) {
        catalog.editItem(actor.id(), id, body);
    }

    record ItemLimits(List<CatalogService.Limits> rows) {}

    @PutMapping("/item-limits")
    void itemLimits(@AuthenticationPrincipal User actor, @RequestBody ItemLimits body) {
        catalog.setLimits(actor.id(), body.rows());
    }

    @PostMapping("/items/{id}/{action:activate|deactivate}")
    void itemActive(@AuthenticationPrincipal User actor, @PathVariable long id, @PathVariable String action) {
        catalog.setItemActive(actor.id(), id, action.equals("activate"));
    }

    @GetMapping("/manufacturers")
    List<CatalogService.Manufacturer> manufacturers() {
        return catalog.manufacturers();
    }

    @PostMapping("/manufacturers")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Long> createManufacturer(@AuthenticationPrincipal User actor, @RequestBody NewManufacturer body) {
        return Map.of("id", catalog.createManufacturer(actor.id(), body.name()));
    }

    @PostMapping("/manufacturers/{id}/{action:activate|deactivate}")
    void manufacturerActive(@AuthenticationPrincipal User actor, @PathVariable long id, @PathVariable String action) {
        catalog.setManufacturerActive(actor.id(), id, action.equals("activate"));
    }

    @GetMapping("/products")
    List<CatalogService.Product> products() {
        return catalog.products();
    }

    @PostMapping("/products")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Long> createProduct(@AuthenticationPrincipal User actor, @RequestBody CatalogService.NewProduct body) {
        return Map.of("id", catalog.createProduct(actor.id(), body));
    }

    @PostMapping("/products/{id}/{action:activate|deactivate}")
    void productActive(@AuthenticationPrincipal User actor, @PathVariable long id, @PathVariable String action) {
        catalog.setProductActive(actor.id(), id, action.equals("activate"));
    }

    @PostMapping("/products/confirm")
    Map<String, Integer> confirm(@AuthenticationPrincipal User actor, @RequestBody Confirm body) {
        return Map.of("confirmed", catalog.confirm(actor.id(), body.ids(), body.substitutable()));
    }

    @PostMapping("/products/{id}/revoke")
    void revoke(@AuthenticationPrincipal User actor, @PathVariable long id, @RequestBody Revoke body) {
        catalog.revoke(actor.id(), id, body.reason());
    }

    @PostMapping("/imports")
    ImportService.Report importFile(@AuthenticationPrincipal User actor, @RequestParam("file") MultipartFile file)
            throws IOException {
        return imports.run(actor.id(), file.getOriginalFilename(), file.getBytes());
    }
}
