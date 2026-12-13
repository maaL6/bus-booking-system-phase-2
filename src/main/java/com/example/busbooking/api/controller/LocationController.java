package com.example.busbooking.api.controller;

import com.example.busbooking.api.dto.location.LocationResponse;
import com.example.busbooking.api.mapper.LocationDtoMapper;
import com.example.busbooking.business.service.LocationService;
import com.example.busbooking.cache.AppCacheClient;
import io.swagger.v3.oas.annotations.Operation;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import java.util.List;

@RestController
@RequestMapping("/api/locations")
public class LocationController {
    private final LocationService service;
    private final LocationDtoMapper mapper;
    private final AppCacheClient cache;

    public LocationController(LocationService service, LocationDtoMapper mapper) {
        this(service, mapper, AppCacheClient.noop());
    }

    @Autowired
    public LocationController(LocationService service, LocationDtoMapper mapper, AppCacheClient cache) {
        this.service = service;
        this.mapper = mapper;
        this.cache = cache;
    }

    @GetMapping
    @Operation(summary = "List locations for trip search")
    public List<LocationResponse> list(@RequestParam(required = false) String q) {
        return cache.getLocations(q, () -> service.searchCatalog(q).stream().map(mapper::toResponse).toList());
    }
}
