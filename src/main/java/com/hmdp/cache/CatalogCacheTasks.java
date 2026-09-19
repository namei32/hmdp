package com.hmdp.cache;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
public class CatalogCacheTasks {
    private final JdbcTemplate jdbc;
    public record Task(String name,long id,long generation,String token) {}
    public void request(String name,long id) {
        jdbc.update("""
                INSERT INTO catalog_cache_task(cache_name,cache_id) VALUES (?,?)
                ON DUPLICATE KEY UPDATE generation=generation+1,next_at=NOW(3),lease_token=NULL
                """,name,id);
    }
    public List<Task> due() {
        return jdbc.query("""
                SELECT cache_name,cache_id,generation FROM catalog_cache_task
                WHERE pending=1 AND next_at<=NOW(3) ORDER BY next_at LIMIT 100
                """,(rs,n)->new Task(rs.getString(1),rs.getLong(2),rs.getLong(3),null));
    }
    public Task claim(Task task) {
        String token=UUID.randomUUID().toString();
        int changed=jdbc.update("""
                UPDATE catalog_cache_task SET lease_token=?,next_at=TIMESTAMPADD(SECOND,30,NOW(3))
                WHERE cache_name=? AND cache_id=? AND generation=? AND pending=1 AND next_at<=NOW(3)
                """,token,task.name(),task.id(),task.generation());
        return changed==1?new Task(task.name(),task.id(),task.generation(),token):null;
    }
    public void complete(Task task) {
        jdbc.update("""
                UPDATE catalog_cache_task SET applied_generation=?,lease_token=NULL
                WHERE cache_name=? AND cache_id=? AND generation=? AND lease_token=?
                """,task.generation(),task.name(),task.id(),task.generation(),task.token());
    }
    public void retry(Task task) {
        jdbc.update("""
                UPDATE catalog_cache_task SET next_at=TIMESTAMPADD(SECOND,5,NOW(3)),lease_token=NULL
                WHERE cache_name=? AND cache_id=? AND lease_token=?
                """,task.name(),task.id(),task.token());
    }
}
