package com.yachiqo.spotgo.parking.interfaces.rest;

import com.yachiqo.spotgo.iam.infrastructure.security.SpotgoUserPrincipal;
import com.yachiqo.spotgo.parking.application.ParkingPaymentGateway;
import com.yachiqo.spotgo.parking.application.internal.commandservices.ParkingCommandServiceImpl;
import com.yachiqo.spotgo.parking.infrastructure.imaging.FloorPlanDetector;
import com.yachiqo.spotgo.parking.interfaces.rest.resources.ParkingResources.ZoneBody;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/floor-plans")
@PreAuthorize("hasRole('PARKING_ADMIN')")
public class FloorPlanImagesController {
    private final FloorPlanDetector detector;
    private final ParkingCommandServiceImpl parking;

    public FloorPlanImagesController(FloorPlanDetector detector, ParkingCommandServiceImpl parking) {
        this.detector = detector;
        this.parking = parking;
    }

    public record PreviewBody(@NotNull @Size(min=1,max=FloorPlanDetector.MAX_BYTES) byte[] image) {}
    public record PublishBody(UUID zoneId, @Valid ZoneBody newZone,
                              @NotNull @PositiveOrZero Integer expectedVersion,
                              @NotNull @Size(min=1,max=FloorPlanDetector.MAX_BYTES) byte[] image,
                              @Size(max=250) Map<String, Object> spotTypes) {}
    public record View(UUID zoneId, int version, String fileReference, boolean hasImage,
                       List<Map<String,Object>> elements, ParkingPaymentGateway.SpotBillingResult billing) {}

    @PostMapping("/preview")
    @Operation(summary="Detect spot rectangles in a PNG or JPEG floor plan", description="Parses the uploaded image and returns candidate parking spot rectangles for review.")
    public FloorPlanDetector.Detection preview(@Valid @RequestBody PreviewBody body) {
        return detector.detect(body.image());
    }

    public record SpotTypesBody(@NotNull @PositiveOrZero Integer expectedVersion,
            @NotNull @Size(min=1,max=250) Map<String, Object> spotTypes) {}

    @PutMapping("/zones/{zoneId}/spot-types")
    @Operation(summary="Update published parking spot types", description="Changes the types of selected spots in the published plan after checking the expected version.")
    public void updateSpotTypes(@AuthenticationPrincipal SpotgoUserPrincipal actor, @PathVariable UUID zoneId,
                                @Valid @RequestBody SpotTypesBody body) {
        parking.updatePublishedSpotTypes(actor, zoneId, body.expectedVersion(), labels(body.spotTypes()));
    }

    @GetMapping("/current")
    @Operation(summary="Get the currently published floor plan and its parking spot geometry", description="Returns the published plan and spot geometry for the requested zone.")
    public ResponseEntity<View> current(@AuthenticationPrincipal SpotgoUserPrincipal actor, @RequestParam UUID zoneId) {
        return parking.currentFloorPlan(actor,zoneId).map(plan->ResponseEntity.ok(view(plan)))
                .orElseGet(()->ResponseEntity.noContent().build());
    }

    @GetMapping("/{floorPlanId}/image")
    @Operation(summary="Download an uploaded floor plan image for a zone in my tenant", description="Returns the source image of the requested floor plan when it belongs to the assigned tenant.")
    public ResponseEntity<byte[]> image(@AuthenticationPrincipal SpotgoUserPrincipal actor, @PathVariable UUID floorPlanId) {
        var plan=parking.plan(floorPlanId);
        parking.admin(actor,parking.zone(plan.getZoneId()).getTenantId());
        if(plan.getImageContent()==null)throw ParkingCommandServiceImpl.missing("Floor plan image");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.parseMediaType(plan.getImageContentType())).body(plan.getImageContent());
    }

    @PostMapping("/publish-image")
    @Operation(summary="Publish a detected map and reconcile its parking spots in one transaction", description="Publishes the uploaded plan and reconciles its detected spots against the current layout.")
    public View publish(@AuthenticationPrincipal SpotgoUserPrincipal actor, @Valid @RequestBody PublishBody body) {
        if(body.zoneId()!=null)parking.admin(actor,parking.zone(body.zoneId()).getTenantId());
        var zone=body.newZone();
        var draft=zone==null?null:new ParkingCommandServiceImpl.ZoneDraft(
                zone.name(),zone.location(),zone.colorCode(),zone.allowedProfileTypes());
        return view(parking.publishDetectedFloorPlan(actor,body.zoneId(),draft,body.expectedVersion(),
                body.image(),detector.detect(body.image()),labels(body.spotTypes())));
    }

    private static Map<String,java.util.Set<ParkingCommandServiceImpl.FloorPlanSpotType>> labels(
            Map<String,Object> input) {
        if(input==null)return Map.of();
        var result=new java.util.LinkedHashMap<String,java.util.Set<ParkingCommandServiceImpl.FloorPlanSpotType>>();
        input.forEach((code,value)->{
            var labels=java.util.EnumSet.noneOf(ParkingCommandServiceImpl.FloorPlanSpotType.class);
            if(value instanceof String label)labels.add(ParkingCommandServiceImpl.FloorPlanSpotType.valueOf(label));
            else if(value instanceof List<?> values){
                for(var item:values){
                    if(!(item instanceof String label))throw new IllegalArgumentException("Invalid parking spot label.");
                    labels.add(ParkingCommandServiceImpl.FloorPlanSpotType.valueOf(label));
                }
            }else throw new IllegalArgumentException("Invalid parking spot labels.");
            result.put(code,labels);
        });
        return result;
    }
    private static View view(ParkingCommandServiceImpl.PublishedFloorPlan result) {
        var plan=result.plan();
        boolean hasImage = plan.getImageContent() != null;
        String reference = hasImage ? "/api/v1/floor-plans/" + plan.getId() + "/image" : plan.getFileReference();
        return new View(plan.getZoneId(),plan.getVersion(),reference,hasImage,
                result.elements(),result.billing());
    }
}
