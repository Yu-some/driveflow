CREATE TEMPORARY TABLE show_n (n INT PRIMARY KEY);
INSERT INTO show_n WITH RECURSIVE nums(n) AS (SELECT 0 UNION ALL SELECT n+1 FROM nums WHERE n<29) SELECT n FROM nums;
INSERT INTO store(id,city,name,address,phone,category,latitude,longitude,directions)
SELECT n+1,city,CONCAT(city,ELT(1+n%3,'中心店','高铁站店','机场店')),
 CONCAT(city,'示范路 ',n+1,' 号'),CONCAT('000-',LPAD(n+1,8,'0')),
 ELT(1+n%3,'CITY','RAILWAY','AIRPORT'),lat+(n%3)*0.025,lng-(n%3)*0.032,
 ELT(1+n%3,'服务大厅一层取车','出站后前往东侧停车场','到达层 3 号门外取车')
FROM (SELECT n,ELT(n DIV 3-1,'上海','南京','杭州','武汉','成都','重庆','广州','深圳') city,
 ELT(n DIV 3-1,31.23,32.06,30.27,30.59,30.57,29.56,23.13,22.54) lat,
 ELT(n DIV 3-1,121.47,118.80,120.16,114.30,104.07,106.55,113.26,114.06) lng
 FROM show_n WHERE n BETWEEN 6 AND 29) s;
UPDATE store SET category=ELT(id,'CITY','RAILWAY','AIRPORT','RAILWAY','AIRPORT','CITY'),
 latitude=ELT(id,39.12,39.06,39.13,39.86,40.08,39.92),
 longitude=ELT(id,117.20,117.06,117.36,116.38,116.59,116.45) WHERE id<=6;
INSERT INTO store_time_slot(store_id,start_hour,capacity)
 SELECT s.id,n,12 FROM store s JOIN show_n ON n>=s.open_hour AND n<s.close_hour WHERE s.id>6;
DROP TEMPORARY TABLE show_n;
