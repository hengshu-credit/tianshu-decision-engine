package com.hengshucredit.rule.server.ai;

import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.upload.UploadSecurity;
import lombok.RequiredArgsConstructor;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 字段表只读解析，不执行工作簿公式，不将原件发给模型。 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/rule/ai")
@RequirePermission(AiController.USE)
public class AiFieldSheet {
    private final AiFiles files;

    @PostMapping(value="/field-sheet",consumes="multipart/form-data")
    @RequirePermission("model:edit")
    public ApiResponse<List<List<String>>> parse(@RequestParam("file") MultipartFile file) throws IOException {
        files.owner();
        String name=UploadSecurity.filename(file.getOriginalFilename());
        if(!name.toLowerCase(Locale.ROOT).endsWith(".xlsx"))throw new IllegalArgumentException("请选择 XLSX 字段表");
        var bytes=UploadSecurity.read(file,5<<20);
        files.scan(bytes);
        OfficeDocument.validate("xlsx",bytes);
        return ApiResponse.ok(rows(bytes));
    }

    static List<List<String>> rows(byte[] bytes) throws IOException {
        var result=new ArrayList<List<String>>();
        var formatter=new DataFormatter(Locale.ROOT);
        int size=0;
        try(var book=new XSSFWorkbook(new ByteArrayInputStream(bytes))){
            if(book.getNumberOfSheets()==0)throw new IllegalArgumentException("工作簿缺少工作表");
            var sheet=book.getSheetAt(0);
            for(var row:sheet) {
                if(row.getLastCellNum()>48 || result.size()>5000)throw new IllegalArgumentException("字段表最多 5000 行、48 列");
                var cells=new ArrayList<String>();
                for(int i=0;i<row.getLastCellNum();i++){
                    var cell=row.getCell(i);
                    if(cell!=null && (cell.getCellType()==CellType.FORMULA || cell.getCellType()==CellType.ERROR))
                        throw new IllegalArgumentException("字段表不接受公式或错误值，请先粘贴为值");
                    String value=formatter.formatCellValue(cell);
                    if((size+=value.length())>500000)throw new IllegalArgumentException("字段表过长");
                    cells.add(value);
                }
                if(cells.stream().anyMatch(c->!c.isBlank()))result.add(cells);
            }
        }
        if(result.size()<2)throw new IllegalArgumentException("第一张表需含表头及字段记录");
        return result;
    }
}
