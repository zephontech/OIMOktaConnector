/*
 * To change this license header, choose License Headers in Project Properties.
 * To change this template file, choose Tools | Templates
 * and open the template in the editor.
 */
package tech.zephon.oim.okta.utils;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 *
 * @author Frederick.Forester
 */
public class ReportFile {
    
    private String reportFile;

    public ReportFile(String reportFile) {
        this.reportFile = reportFile;
    }
    
    public void writeLines(List<Map> records)
    {
        List<String> lines = new ArrayList();
        for(Map record : records)
        {
            Set<String> keys = record.keySet();
            String line = "";
            for(String key : keys)
            {
                if (line.isEmpty())
                {
                    line = (String)record.get(key);
                }
                else
                {
                    line = line + "," + (String)record.get(key);
                }
            }
            lines.add(line);
        }
        try
        {
            this.appendToFile(lines);
        }
        catch(Exception e)
        {
        }
        records.clear();
    }
    
    public void appendToFile(List<String> lines) throws Exception
    {
        FileWriter fr = null;
        BufferedWriter br = null;
        PrintWriter pr = null;
        
        try
        {
            File file = new File(this.reportFile);
            fr = new FileWriter(file,true);
            br = new BufferedWriter(fr);
            pr = new PrintWriter(br);
            for(String line : lines)
            {
                pr.println(line);
            }
            
        }
        catch(Exception e)
        {
            throw e;
        }
        finally
        {
            pr.close();
            br.close();
            fr.close();
        }
    }
}
