package com.learning.ai.controller;

import com.learning.ai.model.ChatRequest;
import com.learning.ai.model.MapAction;
import com.learning.ai.service.GeoAiService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * GeoAI 接口入口：供前端 Cesium 页面调用。
 */
@RestController
@RequestMapping("/api/geo")
public class GeoAiController {

    private final GeoAiService geoAiService;

    public GeoAiController(GeoAiService geoAiService) {
        this.geoAiService = geoAiService;
    }

    /**
     * 示例请求体：
     * { "sessionId": "map-1", "message": "飞到杭州西湖，标一个青色点，拉近到3000米" }
     */
    @PostMapping("/command")
    public MapAction command(@Valid @RequestBody ChatRequest request) {
        return geoAiService.parseCommand(request.message());
    }
}
