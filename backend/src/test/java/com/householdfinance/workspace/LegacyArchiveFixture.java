package com.householdfinance.workspace;
import java.util.*;
/** Construct actual old schemas, rather than merely relabelling a current archive. */
public final class LegacyArchiveFixture {
  public static Map<String,WorkspaceBackupService.TableData> tables(WorkspaceBackupService.Archive archive,int version){
    var names=switch(version){
      case 1->WorkspaceBackupService.V1_TABLES;
      case 2->WorkspaceBackupService.V2_TABLES;
      case 3->WorkspaceBackupService.V3_TABLES;
      case 4->WorkspaceBackupService.TABLES;
      case 5->WorkspaceBackupService.V5_TABLES;
      case 6->WorkspaceBackupService.V6_TABLES;
      case 7->WorkspaceBackupService.V7_TABLES;
      case 8->WorkspaceBackupService.V8_TABLES;
      case 9,10->WorkspaceBackupService.V10_TABLES;
      case 11->WorkspaceBackupService.V11_TABLES;
      case 13->WorkspaceBackupService.V13_TABLES;
      case 14->WorkspaceBackupService.V14_TABLES;
      case 15->WorkspaceBackupService.V15_TABLES;
      case 17->WorkspaceBackupService.V17_TABLES;
      default->throw new IllegalArgumentException("Expected a legacy backup version");
    };
    Map<String,WorkspaceBackupService.TableData> result=new LinkedHashMap<>();
    for(String table:names){var data=archive.tables().get(table);List<Integer> keep=new ArrayList<>();for(int i=0;i<data.columns().size();i++){String column=data.columns().get(i);if(version<5&&Set.of("OWNER_ID","SHARED","ACTOR_ID","SCOPE_REFS").contains(column))continue;if(version<7&&table.equals("LEDGER_ENTRIES")&&Set.of("CATEGORY_ID","REVIEW_STATE","LINKED_ENTRY_ID","LINK_TYPE").contains(column))continue;if(version<10&&table.equals("LEDGER_ENTRIES")&&Set.of("ALLOCATIONS","ALLOCATION_REVISION").contains(column))continue;keep.add(i);}
      var columns=keep.stream().map(data.columns()::get).toList();var rows=data.rows().stream().map(row->keep.stream().map(row::get).toList()).toList();result.put(table,new WorkspaceBackupService.TableData(columns,rows));
    }return result;
  }
}
