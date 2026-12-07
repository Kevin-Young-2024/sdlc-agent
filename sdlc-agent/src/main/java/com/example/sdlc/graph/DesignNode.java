package com.example.sdlc.graph;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.example.sdlc.design.DesignService;
import com.example.sdlc.design.DesignSpec;
import com.example.sdlc.requirement.RequirementSpec;
import org.springframework.stereotype.Component;

import java.util.Map;

/** 设计节点：需求门通过后，生成技术方案 + 对抗式自审 */
@Component
public class DesignNode implements NodeAction {

    private final DesignService designService;

    public DesignNode(DesignService designService) {
        this.designService = designService;
    }

    @Override
    public Map<String, Object> apply(OverAllState state) throws Exception {
        RequirementSpec spec = (RequirementSpec) state.value("spec")
                .orElseThrow(() -> new IllegalStateException("状态中缺少 spec"));

        DesignSpec design = designService.design(spec);

        return Map.of(
                "design", design,
                "needHumanReview", design.needsHumanReview()
        );
    }
}
