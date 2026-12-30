package com.qgyun.hltgq.hltgqsite.controller;

import com.baomidou.mybatisplus.core.metadata.OrderItem;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.qgyun.hltgq.hltgqsite.auth.DataScopeService;
import com.qgyun.hltgq.hltgqsite.auth.RequireAdmin;
import com.qgyun.hltgq.hltgqsite.entity.StStinfo;
import com.qgyun.hltgq.hltgqsite.service.StStinfoService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.List;

/**
 * 站点档案接口。
 * <p>数据范围：受限登录人（mth / hlt，见 DataScopeService）的 list / page / 单查
 * 按所属范围过滤站点（麻塘湖登录人仅见麻塘湖站点，花凉亭登录人仅见花凉亭站点）；
 * 非受限登录人与管理员全量。
 * <p>写保护：新增 / 修改 / 删除为站点档案基础数据维护，仅系统管理员可操作（@RequireAdmin）。
 */
@RestController
@RequestMapping("/st-stinfo")
public class StStinfoController {

    @Autowired
    private StStinfoService stStinfoService;

    @Autowired
    private DataScopeService dataScopeService;

    /** 受限范围过滤：按站点编号 / 档案主键判定归属 */
    private List<StStinfo> filterByScope(List<StStinfo> rows) {
        if (!dataScopeService.isMthScoped() || rows == null || rows.isEmpty()) {
            return rows;
        }
        List<StStinfo> out = new ArrayList<>();
        for (StStinfo s : rows) {
            if (s == null) {
                continue;
            }
            if (dataScopeService.matchesArchive(null, s.getStcd(), s.getId())) {
                out.add(s);
            }
        }
        return out;
    }

    @GetMapping("/list")
    public List<StStinfo> list() {
        return filterByScope(stStinfoService.list());
    }

    @GetMapping("/page")
    public Page<StStinfo> page(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        // 受限范围下先过滤再内存分页（站点档案量级小，全量过滤成本可忽略）
        List<StStinfo> rows = filterByScope(stStinfoService.list());
        int total = rows.size();
        int from = Math.min((page - 1) * size, total);
        int to = Math.min(from + size, total);
        Page<StStinfo> result = new Page<>(page, size);
        result.setTotal(total);
        result.setRecords(new ArrayList<>(rows.subList(from, to)));
        return result;
    }

    @GetMapping("/{stcd}")
    public StStinfo getById(@PathVariable String stcd) {
        StStinfo info = stStinfoService.getById(stcd);
        if (info != null) {
            dataScopeService.assertStationVisible(info.getStcd() != null ? info.getStcd() : info.getId());
        }
        return info;
    }

    @RequireAdmin
    @PostMapping
    public boolean save(@RequestBody StStinfo stStinfo) {
        return stStinfoService.saveOrUpdate(stStinfo);
    }

    @RequireAdmin
    @PutMapping("/{stcd}")
    public boolean update(@PathVariable String stcd, @RequestBody StStinfo stStinfo) {
        stStinfo.setStcd(stcd);
        return stStinfoService.updateById(stStinfo);
    }

    @RequireAdmin
    @DeleteMapping("/{stcd}")
    public boolean delete(@PathVariable String stcd) {
        return stStinfoService.removeById(stcd);
    }
}
